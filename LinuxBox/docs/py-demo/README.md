# 我的第一个 Python 程序

在「掌上Linux」的 VS Code 里写 Python 的示例项目。

- `hello.py`：主程序，按 F5 可以直接运行 / 调试
- `.vscode/launch.json`：调试配置（Python 文件 + 当前文件）
- `.vscode/settings.json`：项目级设置（已关掉干扰提示）

## 怎么跑

1. 在 VS Code 里打开 `/root/python-demo/hello.py`
2. 点右上角 ▶ 运行，或按 `F5` 调试
3. 终端里也可以直接：`python3 hello.py`

## 装第三方库

```bash
pip install requests
```

（这台平板上的 Python 已放开 pip 的系统级安装，直接 `pip install` 即可。）