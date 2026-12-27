#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""掌上Linux 1.20.0 声音过桥服务端。

容器里没有声卡，pulse 的 tablet（null sink）只把声音混进内存；
本脚本用 parec 抓 tablet.monitor 的 PCM，通过 TCP 127.0.0.1:<port>
推给 App 的 AudioBridge，App 再喂给 Android 的 AudioTrack。

为什么不用 FIFO：管道没有读端时 write 会把整个模块永久堵死，
App 一旦切后台/被杀就再也恢复不了。TCP 没有这个问题——
没有客户端就不抓音，客户端断了下次连上重新开一路 parec。
"""
import socket
import subprocess
import sys

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 47130
DEV = "tablet.monitor"
CHUNK = 4096


def spawn():
    return subprocess.Popen(
        ["parec", "--device=" + DEV, "--raw", "--format=s16le",
         "--rate=48000", "--channels=2", "--latency-msec=60"],
        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=0)


def serve(conn):
    p = spawn()
    try:
        while True:
            data = p.stdout.read(CHUNK)
            if not data:
                break
            conn.sendall(data)
    except OSError:
        pass
    finally:
        try:
            p.kill()
        except OSError:
            pass


def main():
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        srv.bind(("127.0.0.1", PORT))
    except OSError:
        return  # 已经有一份在跑
    srv.listen(2)
    while True:
        try:
            conn, _ = srv.accept()
        except OSError:
            continue
        try:
            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError:
            pass
        try:
            serve(conn)
        finally:
            try:
                conn.close()
            except OSError:
                pass


if __name__ == "__main__":
    main()
