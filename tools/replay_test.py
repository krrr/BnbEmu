# -*- coding: utf-8 -*-
"""
协议帧格式与关键流程烟雾测试：把 tools/replay_*_cs.bin 里的真实 C→S 原始字节流回放给本地模拟器，
验证 Netty 帧封装、加解密、CRC8 校验以及核心握手/阶段回复链不缺包。

定位说明：
  - 本脚本只守「传输层帧格式 + 阶段必要 opcode 集合 + 极少数结构不变量」；
  - 不再逐字节比对早期第三方私服抓包 (cap/*.bin)，避免正常业务演化被旧抓包卡住；
  - 单包结构化编码回归由 Kotlin 单元测试 (mvn test) 负责。

用法: 先启动模拟器 (mvn compile exec:java)，再运行 python tools/replay_test.py
"""
import os
import socket
import struct
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from decode_final import dec_s2c

BANNER_BODY = bytes.fromhex("0000120012000000000100000000000037000000")
PORT = 3838


def read_exact(s: socket.socket, n: int) -> bytes:
    buf = b""
    while len(buf) < n:
        d = s.recv(n - len(buf))
        if not d:
            raise ConnectionError(f"连接被关闭, 已收到 {buf.hex(' ')!r}")
        buf += d
    return buf


def collect(s: socket.socket, seconds: float = 1.5):
    s.settimeout(0.3)
    data, end, saw_eof = b"", time.time() + seconds, False
    while time.time() < end:
        try:
            d = s.recv(65536)
            if not d:
                saw_eof = True
                break
            data += d
        except socket.timeout:
            pass
    return data, saw_eof


def verify_practice_invariants(pkts_by_op: dict):
    """校验局内启动关键包的纯结构不变量（不绑定具体业务数值或旧抓包字节）。"""
    op112 = pkts_by_op.get(112, [None])[0]
    if op112 is not None:
        slot_count = op112[26] ^ 0x5A
        spawns = [op112[28 + 17 * n] ^ 0x5A for n in range(slot_count)]
        assert all(0 <= sp <= 7 for sp in spawns) and len(set(spawns)) == slot_count, (
            f"[practice] op112 spawnPos 必须是 0..7 的不重复排列: {spawns}"
        )
        print(f"[practice] op112 结构校验 ✓ (slots={slot_count}, spawns={spawns})")

    op136 = pkts_by_op.get(136, [None])[0]
    if op136 is not None:
        i = 26
        for _ in range(10):
            i += 19 if (op136[i] ^ 0x5A) else 1
        assert i == len(op136), f"[practice] op136 10槽位表结构长度不符: walked={i}, actual={len(op136)}"
        print(f"[practice] op136 结构校验 ✓ ({len(op136)}B)")


def replay(name: str, blob: bytes, expect_ops: set, extra_check=None):
    s = socket.create_connection(("127.0.0.1", PORT), timeout=5)
    try:
        # 1) 握手 banner: [0x00][len:2 BE 明文][payload 明文]
        hdr = read_exact(s, 3)
        assert hdr[0] == 0, f"[{name}] banner 首字节非 0x00: {hdr[0]:02X}"
        blen = struct.unpack(">H", hdr[1:3])[0]
        body = read_exact(s, blen)
        assert body == BANNER_BODY, f"[{name}] banner 逐字节不匹配: {body.hex(' ')}"
        print(f"[{name}] banner ✓ len={blen}")

        # 2) 一次性发送粘包 C→S 流，压测解码器分幀并读取 S→C 回应
        s.sendall(blob)
        out, saw_eof = collect(s)
        assert not saw_eof, f"[{name}] 连接被服务端意外断开 (帧格式/CRC 解码失败)"

        # 3) S→C 全部帧必须按 seq=43 起顺利解密且 CRC8 全过
        pkts = dec_s2c(out)
        good = [p for p in pkts if p["crc_ok"]]
        assert len(good) == len(pkts), f"[{name}] CRC8 失败 {len(pkts) - len(good)}/{len(pkts)}"

        ops = []
        pkts_by_op = {}
        for p in good:
            raw = p["p"]
            op = struct.unpack(">H", raw[:2])[0] ^ 0xA569 if len(raw) >= 2 else -1
            ops.append(op)
            pkts_by_op.setdefault(op, []).append(raw)

        print(f"[{name}] S→C ✓ {len(pkts)} 包全部 CRC8 通过, ops={ops}")
        missing = expect_ops - set(ops)
        assert not missing, f"[{name}] 缺少预期回应 opcode: {missing}"

        if extra_check is not None:
            extra_check(pkts_by_op)
    finally:
        s.close()


if __name__ == "__main__":
    base = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

    def load_bin(rel: str) -> bytes:
        with open(os.path.join(base, rel), "rb") as f:
            return f.read()

    # 1) start: 首连开启 → 启动推送
    replay("first", load_bin("tools/replay_first_cs.bin"), {193, 2, 67, 1, 51})

    # 2) login: 登录票据 + 频道列表 + 选频道
    replay("login", load_bin("tools/replay_login_cs.bin"), {4, 11, 13, 12})

    # 3) enter: 进频道连线握手 + 大厅批次 + 进频道名册推送
    replay(
        "enter",
        load_bin("tools/replay_enter_cs.bin"),
        {
            48, 13, 14, 97, 122, 87, 423,
            310, 302, 254, 72, 293, 78, 4, 227, 60,
            413, 198, 200, 274, 212, 210, 65, 204, 66, 20, 261, 247, 81,
        },
    )

    # 4) connect: op 6 取进频道连线地址 → 必须回 op 7
    replay("connect", load_bin("tools/replay_connect_cs.bin"), {7})

    # 5) practice: op 7 + op 75 进练习房 + op 92 开局（另校验 op 112/136 纯结构不变量）
    replay(
        "practice",
        load_bin("tools/replay_practice_cs.bin"),
        {87, 83, 4, 113, 100, 108, 106, 114, 104, 105, 103, 198, 423, 111, 112, 136, 175, 137},
        extra_check=verify_practice_invariants,
    )

    print("ALL PASS")
