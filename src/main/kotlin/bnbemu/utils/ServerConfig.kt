package bnbemu.utils

import bnbemu.domain.CharacterType
import bnbemu.domain.DEFAULT_LEVEL
import bnbemu.domain.DEFAULT_LUCCI
import bnbemu.server.BattleConfig
import com.charleskorn.kaml.EmptyYamlDocumentException
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlNull
import com.charleskorn.kaml.YamlScalar
import com.charleskorn.kaml.decodeFromStream
import kotlinx.serialization.Serializable
import org.tinylog.kotlin.Logger
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path

const val locale = "EN"

const val Ver = 18

val ACP: Charset = Charset.forName("windows-1252")

val debugMode: Boolean
    get() = ServerConfig.current.debugMode

val showDecValue: Boolean
    get() = ServerConfig.current.showDecValue

inline val tickCount
    get() = System.currentTimeMillis().toInt()

@Serializable
data class DatabaseConfig(
    val path: String = "./bnb.db",
)

@Serializable
data class PlayerDefaultsConfig(
    val defaultLucci: Int = DEFAULT_LUCCI,
    val defaultCash: Int = 0,
    val defaultLevel: Int = DEFAULT_LEVEL,
)

@Serializable
data class NetworkConfig(
    val battleUdpHost: String = "127.0.0.1",
    val battleUdpBasePort: Int = 3840,
)

/**
 * 房间默认行为配置（目前只有「建房自动补位机器人」）。
 *
 * 仅作用于普通 PvP / 复活房（`sessionType=0 / 10`）；练习房 / 激战 / 怪物模式的槽位布局固定，不受影响。
 */
@Serializable
data class RoomConfig(
    /** 创建普通 PvP 房时自动入座的服务端 Bot 数量（0 = 不自动添加，上限 7）。 */
    val autoBotCount: Int = 3,
    /** 自动入座 Bot 使用的大脑 ID（`dummy` / `basic` / `tactical`）；非法值回落 `dummy`。 */
    val autoBotBrain: String = "tactical",
    val autoBotBomber: Int = CharacterType.PoshEvie.value,
    /** 创建房间与预置 Bot 房间的默认地图 ID。 */
    val defaultMapId: Int = DEFAULT_MAP_ID,
) {
    companion object {
        const val DEFAULT_MAP_ID = 311
    }
}

@Serializable
data class AppConfig(
    val debugMode: Boolean = true,
    val showDecValue: Boolean = false,
    val database: DatabaseConfig = DatabaseConfig(),
    val player: PlayerDefaultsConfig = PlayerDefaultsConfig(),
    val battle: BattleConfig = BattleConfig(),
    val network: NetworkConfig = NetworkConfig(),
    val room: RoomConfig = RoomConfig(),
)

/**
 * 单机服务端配置管理器：从工作目录 `Config.yaml` 加载配置，缺省字段或空文件自动回落默认值。
 */
object ServerConfig {
    private val defaultPath: Path = Path.of("Config.yaml")
    private val configYaml = Yaml(
        configuration = YamlConfiguration(
            encodeDefaults = true,
            strictMode = false,
        ),
    )

    @Volatile
    var current: AppConfig = loadFromFile(defaultPath, logResult = false)
        private set

    fun load(path: Path = defaultPath): AppConfig {
        val loaded = loadFromFile(path, logResult = true)
        current = loaded
        return loaded
    }

    fun loadFromYaml(yamlText: String): AppConfig {
        val loaded = parseYaml(yamlText, sourceName = "inline")
        current = loaded
        return loaded
    }

    fun resetToDefaults(): AppConfig {
        val defaults = AppConfig()
        current = defaults
        return defaults
    }

    /**
     * 运行时覆盖房间默认行为（不读文件，其余配置保持不变）。
     *
     * 主要给测试用：用例需要「建房不自动补位机器人」时传 `RoomConfig(autoBotCount = 0)`，
     * 避免被工程根目录 `Config.yaml` 里的实际值影响。
     */
    fun overrideRoom(room: RoomConfig): AppConfig {
        current = current.copy(room = room)
        return current
    }

    private fun loadFromFile(path: Path, logResult: Boolean): AppConfig {
        if (!Files.isRegularFile(path)) {
            if (logResult) {
                Logger.info("[Config] 未找到 ${path.toAbsolutePath()}，使用默认单机配置")
            }
            return AppConfig()
        }
        return runCatching {
            val text = Files.readString(path)
            parseYaml(text, sourceName = path.toString()).also { cfg ->
                if (logResult) {
                    Logger.info(
                        "[Config] 已加载 $path | debugMode=${cfg.debugMode} showDecValue=${cfg.showDecValue} " +
                            "db=${cfg.database.path} defaultLucci=${cfg.player.defaultLucci} " +
                            "defaultLevel=${cfg.player.defaultLevel}"
                    )
                }
            }
        }.getOrElse { e ->
            Logger.warn("[Config] 解析 $path 失败，回落默认配置: ${e.message}")
            AppConfig()
        }
    }

    internal fun parseYaml(text: String, sourceName: String = "Config.yaml"): AppConfig {
        if (text.isBlank()) return AppConfig()
        val node = try {
            configYaml.parseToYamlNode(text)
        } catch (_: EmptyYamlDocumentException) {
            return AppConfig()
        }
        if (node is YamlNull) return AppConfig()
        val root = node as? YamlMap ?: run {
            Logger.warn("[Config] $sourceName 根节点不是 YAML Map，回落默认配置")
            return AppConfig()
        }

        val defaults = AppConfig()
        val baseMap = encodeDefaultsMap(defaults)
        val leafOverrides = mutableListOf<Pair<List<String>, YamlNode>>()
        val merged = mergeYamlMaps(
            base = baseMap,
            override = root,
            prefix = emptyList(),
            sourceName = sourceName,
            leafOverrides = leafOverrides,
        )
        if (leafOverrides.isEmpty()) return defaults

        val parsed = runCatching {
            configYaml.decodeFromYamlNode(AppConfig.serializer(), merged)
        }.getOrElse {
            applyLeafOverridesIndividually(baseMap, defaults, leafOverrides, sourceName)
        }
        return parsed.normalized(defaults)
    }

    /** 以运行期默认对象（含 [BattleConfig.defaultOnlineSimConfig]）作为唯一基准，避免 YAML 缺省时回落到无头默认值。 */
    private fun encodeDefaultsMap(defaults: AppConfig): YamlMap {
        val text = configYaml.encodeToString(AppConfig.serializer(), defaults)
        return configYaml.parseToYamlNode(text) as YamlMap
    }

    private fun mergeYamlMaps(
        base: YamlMap,
        override: YamlMap,
        prefix: List<String>,
        sourceName: String,
        leafOverrides: MutableList<Pair<List<String>, YamlNode>>,
    ): YamlMap {
        val overrideByKey = override.entries.entries.associate { it.key.content to it.value }
        val result = LinkedHashMap<YamlScalar, YamlNode>(base.entries.size)
        for ((baseKey, baseValue) in base.entries) {
            val key = baseKey.content
            val userValue = overrideByKey[key]
            if (userValue == null || userValue is YamlNull) {
                result[baseKey] = baseValue
                continue
            }
            val fieldPath = prefix + key
            if (baseValue is YamlMap) {
                if (userValue is YamlMap) {
                    result[baseKey] = mergeYamlMaps(baseValue, userValue, fieldPath, sourceName, leafOverrides)
                } else {
                    Logger.warn("[Config] $sourceName 字段 ${fieldPath.joinToString(".")} 不是 YAML Map，回落默认配置")
                    result[baseKey] = baseValue
                }
            } else {
                result[baseKey] = userValue
                leafOverrides += fieldPath to userValue
            }
        }
        return YamlMap(result, base.path)
    }

    private fun applyLeafOverridesIndividually(
        baseMap: YamlMap,
        defaults: AppConfig,
        leafOverrides: List<Pair<List<String>, YamlNode>>,
        sourceName: String,
    ): AppConfig {
        var acceptedMap = baseMap
        var acceptedConfig = defaults
        for ((fieldPath, userValue) in leafOverrides) {
            val candidateMap = acceptedMap.replaceAt(fieldPath, userValue)
            val decoded = runCatching {
                configYaml.decodeFromYamlNode(AppConfig.serializer(), candidateMap)
            }.getOrElse { e ->
                Logger.warn("[Config] $sourceName 字段 ${fieldPath.joinToString(".")} 解析失败，回落默认配置: ${e.message}")
                null
            }
            if (decoded != null) {
                acceptedMap = candidateMap
                acceptedConfig = decoded
            }
        }
        return acceptedConfig
    }

    private fun YamlMap.replaceAt(path: List<String>, newValue: YamlNode, depth: Int = 0): YamlMap {
        val targetKey = path[depth]
        val updated = LinkedHashMap<YamlScalar, YamlNode>(entries.size)
        for ((k, v) in entries) {
            updated[k] = if (k.content == targetKey) {
                if (depth == path.lastIndex) newValue else (v as YamlMap).replaceAt(path, newValue, depth + 1)
            } else {
                v
            }
        }
        return YamlMap(updated, this.path)
    }

    private fun AppConfig.normalized(defaults: AppConfig): AppConfig = copy(
        database = database.copy(
            path = database.path.ifBlank { defaults.database.path },
        ),
        network = network.copy(
            battleUdpHost = network.battleUdpHost.ifBlank { defaults.network.battleUdpHost },
            battleUdpBasePort = network.battleUdpBasePort.coerceIn(1024, 65500),
        ),
        room = room.copy(
            autoBotCount = room.autoBotCount.coerceIn(0, 7),
            autoBotBrain = room.autoBotBrain.ifBlank { defaults.room.autoBotBrain },
            autoBotBomber = room.autoBotBomber.coerceIn(0, 32),
            defaultMapId = if (room.defaultMapId >= 0) room.defaultMapId else defaults.room.defaultMapId,
        ),
    )
}

private object YamlResourceAnchor

@PublishedApi
internal fun openYamlStream(fileName: String): InputStream {
    val cleanName = fileName.removePrefix("classpath:").trimStart('/')
    val resourcePath = if (cleanName.endsWith(".yaml")) cleanName else "$cleanName.yaml"
    return YamlResourceAnchor::class.java.getResourceAsStream("/$resourcePath")
        ?: Thread.currentThread().contextClassLoader?.getResourceAsStream(resourcePath)
        ?: throw FileNotFoundException("找不到 classpath 资源: /$resourcePath")
}

inline fun <reified T> loadYamlResource(fileName: String): T {
    return openYamlStream(fileName).use {
        Yaml.default.decodeFromStream(it)
    }
}
