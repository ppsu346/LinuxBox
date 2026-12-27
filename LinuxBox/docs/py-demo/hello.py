#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""掌上Linux · Python 示例：猜数字小游戏（用来验证运行/调试都正常）"""

import random


def main() -> None:
    secret = random.randint(1, 100)
    tries = 0
    print("猜数字：我想了一个 1~100 的整数，猜猜看？")
    while True:
        text = input("请输入你猜的数（q 退出）：").strip()
        if text.lower() == "q":
            print("下次再玩～ 答案是", secret)
            return
        if not text.isdigit():
            print("请输入数字哦")
            continue
        guess = int(text)
        tries += 1
        if guess < secret:
            print("小了")
        elif guess > secret:
            print("大了")
        else:
            print(f"猜对啦！答案就是 {secret}，用了 {tries} 次")
            return


if __name__ == "__main__":
    main()