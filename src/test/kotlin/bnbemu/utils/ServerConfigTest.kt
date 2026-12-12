package bnbemu.utils

import bnbemu.server.BattleConfig
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ServerConfigTest {
    @AfterEach
    fun tearDown() {
        ServerConfig.resetToDefaults()
    }

    @Test
    fun `empty, null and non-map yaml fall back to defaults`() {
        val defaults = AppConfig()
        assertEquals(defaults, ServerConfig.parseYaml(""))
        assertEquals(defaults, ServerConfig.parseYaml("   \n# comment only\n"))
        assertEquals(defaults, ServerConfig.parseYaml("null"))
        assertEquals(defaults, ServerConfig.parseYaml("- item1\n- item2"))
    }

    @Test
    fun `ignores unknown keys and normalizes clamped or blank fields`() {
        val cfg = ServerConfig.parseYaml(
            """
            debugMode: false
            unknownRootKey: 123
            database:
              path: "   "
              extra: ignored
            network:
              battleUdpHost: ""
              battleUdpBasePort: 99999
            room:
              autoBotCount: 99
              autoBotBrain: ""
              autoBotBomber: -5
            """.trimIndent(),
        )

        val defaults = AppConfig()
        assertFalse(cfg.debugMode)
        assertEquals(defaults.database.path, cfg.database.path)
        assertEquals(defaults.network.battleUdpHost, cfg.network.battleUdpHost)
        assertEquals(65500, cfg.network.battleUdpBasePort)
        assertEquals(7, cfg.room.autoBotCount)
        assertEquals(defaults.room.autoBotBrain, cfg.room.autoBotBrain)
        assertEquals(0, cfg.room.autoBotBomber)
    }

    @Test
    fun `invalid section falls back independently without breaking other sections`() {
        val cfg = ServerConfig.parseYaml(
            """
            database:
              path: "./custom.db"
            room:
              autoBotCount: not_an_int
            battle:
              winLucci: 777
              monsterStageTransitionDelayOverrideMs: 250
              sim:
                bombFuseMs: 3200
            """.trimIndent(),
        )

        val defaults = AppConfig()
        assertEquals("./custom.db", cfg.database.path)
        assertEquals(defaults.room, cfg.room)
        assertEquals(777, cfg.battle.winLucci)
        assertEquals(250L, cfg.battle.monsterStageTransitionDelayOverrideMs)
        assertEquals(3200L, cfg.battle.sim.bombFuseMs)
        assertEquals(1000L, cfg.battle.sim.gameOverDelayMs)
        assertTrue(cfg.battle.sim.enableChainDetonation)
        assertFalse(cfg.battle.sim.enableAutoOutcome)
    }

    @Test
    fun `explicit zero gameOverDelayMs in battle sim overrides online default`() {
        val cfg = ServerConfig.parseYaml(
            """
            battle:
              sim:
                gameOverDelayMs: 0
            """.trimIndent(),
        )

        assertEquals(0L, cfg.battle.sim.gameOverDelayMs)
        assertFalse(cfg.battle.sim.enableAutoOutcome)
    }

    @Test
    fun `null or empty fields and nested sim preserve sibling settings and online defaults`() {
        val cfg = ServerConfig.parseYaml(
            """
            debugMode:
            showDecValue: true
            database:
              path: null
            room:
              autoBotCount:
              autoBotBrain: basic
            battle:
              winLucci: 777
              sim:
            """.trimIndent(),
        )

        val defaults = AppConfig()
        assertEquals(defaults.debugMode, cfg.debugMode)
        assertTrue(cfg.showDecValue)
        assertEquals(defaults.database.path, cfg.database.path)
        assertEquals(defaults.room.autoBotCount, cfg.room.autoBotCount)
        assertEquals("basic", cfg.room.autoBotBrain)
        assertEquals(777, cfg.battle.winLucci)
        assertEquals(BattleConfig.defaultOnlineSimConfig(), cfg.battle.sim)
    }

    @Test
    fun `single invalid field falls back individually without dropping sibling entries`() {
        val cfg = ServerConfig.parseYaml(
            """
            debugMode: bad_bool
            showDecValue: true
            room:
              autoBotCount: not_an_int
              autoBotBrain: basic
            battle:
              winLucci: bad_int
              loseLucci: 99
              sim:
                bombFuseMs: bad_long
                matchTimeoutMs: 90000
                gameOverDelayMs: null
            """.trimIndent(),
        )

        val defaults = AppConfig()
        assertEquals(defaults.debugMode, cfg.debugMode)
        assertTrue(cfg.showDecValue)
        assertEquals(defaults.room.autoBotCount, cfg.room.autoBotCount)
        assertEquals("basic", cfg.room.autoBotBrain)
        assertEquals(defaults.battle.winLucci, cfg.battle.winLucci)
        assertEquals(99, cfg.battle.loseLucci)
        assertEquals(
            BattleConfig.defaultOnlineSimConfig().copy(matchTimeoutMs = 90_000L),
            cfg.battle.sim,
        )
    }

    @Test
    fun `non-map section or nested sim falls back while keeping valid siblings`() {
        val cfg = ServerConfig.parseYaml(
            """
            room: 123
            battle:
              winLucci: 555
              sim: "not_a_map"
            """.trimIndent(),
        )

        val defaults = AppConfig()
        assertEquals(defaults.room, cfg.room)
        assertEquals(555, cfg.battle.winLucci)
        assertEquals(BattleConfig.defaultOnlineSimConfig(), cfg.battle.sim)
    }

    @Test
    fun `partial or empty battle sim inherits full defaultOnlineSimConfig`() {
        val emptySim = ServerConfig.parseYaml(
            """
            battle:
              sim: {}
            """.trimIndent(),
        )
        assertEquals(BattleConfig.defaultOnlineSimConfig(), emptySim.battle.sim)

        val partialSim = ServerConfig.parseYaml(
            """
            battle:
              sim:
                bombFuseMs: 3200
                enableAutoOutcome: true
            """.trimIndent(),
        )
        assertEquals(
            BattleConfig.defaultOnlineSimConfig().copy(
                bombFuseMs = 3_200L,
                enableAutoOutcome = true,
            ),
            partialSim.battle.sim,
        )
    }
}
