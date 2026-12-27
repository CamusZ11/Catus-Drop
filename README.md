## Catus Drop

在 Android 相册里选好照片和视频，点分享，就能把原文件无线传到 Mac。也可以从录音机或相册分享一段口述，把它整理成一篇 Markdown 笔记，直接存进 Obsidian。

**只传文件，完成下面的安装和 Mac 配对就够了。** 不需要云账号、模型密钥或 Obsidian。转写服务单独配置。

| 手机分享菜单 | 选什么 | 结果 |
| --- | --- | --- |
| 发到 Mac | 图片、视频，可混选 | 走现有 Wi-Fi，图片进 `~/Pictures`，视频进 `~/Movies/Videos` |
| 直连到 Mac | 图片、视频，可混选 | 手机发起临时 5 GHz 连接，保存位置相同 |
| Catus Drop | 录音或视频 | 手机只上传音频，服务端转写、润色并新建笔记 |

原文件按接收到的字节保存。若相册提供「原图」选项，请选择原图。传输会校验 SHA-256，同名同内容只留一份，同名不同内容自动加序号。中断后可以续传。

**点「直连到 Mac」会立即开始。** Mac 会短暂离开原 Wi-Fi，可能中断会议或下载。传完或失败后会尝试切回，直连建不起来时剩余文件改走普通 Wi-Fi。需要持续联网时选「发到 Mac」。

## 安装 Android 应用

当前版本面向个人自建，一台 Mac 配一部 Android 手机。普通传输要求 Android 9 或更高版本。直连需要 Android 13 或更高版本、附近设备权限、手机支持同时连接 Wi-Fi 和建立 Wi-Fi Direct 群组。不同品牌的系统支持有差异。

在 Mac 上下载并解压本仓库，打开终端进入含有本 README 的目录。以下命令使用 Homebrew 和 macOS 自带的 zsh。

1. 安装 JDK 21、Python 3.11 和 Android 调试工具

```sh
brew install openjdk@21 python@3.11
brew install --cask android-platform-tools
export JAVA_HOME="$(brew --prefix openjdk@21)"
```

2. 下载并校验 Android SDK 组件，构建本机签名的安装包

```sh
bash catus-android/setup-sdk.sh
bash catus-android/build.sh
bash catus-android/tests/check-apk.sh
```

脚本使用 Android SDK Platform 36 修订版 2 和 Build Tools 36.0.0。请先阅读并接受 [Android SDK 许可协议](https://developer.android.com/studio/terms)。默认安装在项目的 `.tools/`。如果已有其他版本的 SDK，可在这三条命令前执行 `unset ANDROID_HOME`，避免改动已有目录。

3. 手机开启 USB 调试，用数据线连接 Mac，只授权你信任的电脑

```sh
adb -d get-state
adb -d install --no-incremental -r catus-android/build/app/Catus.apk
```

第一条应返回 `device`。如果手机要求验证身份，在手机上完成安装。配对脚本会比对手机安装包和本地构建结果，请先完成安装再配对。

## 配对 Mac

两端连上同一个可信的 Wi-Fi，保持 Mac 唤醒。当前接收端使用 Mac 的 `en0` 接口和私有 IPv4 地址。用 `networksetup -listallhardwareports` 确认 Wi-Fi 的设备名。如果是其他接口，请先将 `catus-mac/` 下三个运行脚本里的 `en0` 改成对应名称。

```sh
python3.11 catus-mac/install.py
python3.11 catus-mac/install.py --pair
```

第一条生成本机证书和随机配对凭据，并安装登录时启动的接收端。第二条在 USB 连接下把配对信息写入手机应用的私有目录。若系统询问本地网络、入站连接或文件夹访问，请允许接收端访问所需资源。

看到 `Mac pairing verified` 后即可拔线。先从相册分享一张图片到「发到 Mac」，在 Finder 按 `⌘⇧G`，输入 `~/Pictures` 查看。应用里会显示传输进度和完成状态。仅使用文件传输时，可忽略未配对转写服务的提示。

- 提示直连未登记时，普通传输仍可用。两端连回同一已保存的 Wi-Fi，再运行配对命令
- 直连使用 5180 MHz 和常见的 Android 组主地址 `192.168.49.1`。不支持时回退普通传输
- Mac 的局域网地址或网关变化后，如需继续直连，请重新配对
- 支持 JPG、PNG、HEIC、WebP、AVIF、DNG、MP4、MOV 等，完整列表见 [receiver.py](catus-mac/receiver.py)
- 自定义目录可修改该文件中的 `PICTURES` 和 `DEST`，再运行安装命令。目录需要和暂存区在同一卷并支持硬链接

## 可选的录音和视频转写

服务可以运行在这台 Mac 上。它通过 FFmpeg 切分音频，把音频片段发给配置的模型服务，再把转写文字发给润色模型。**使用外部模型会发送音频和文字，也可能产生费用。** 不会把整段视频提交给模型。文件传输和转写互相独立。

### 启动服务

在仓库根目录运行下列命令。把笔记目录换成你自己的 Obsidian 库内路径，也可以用普通目录。密钥在终端隐藏输入，不会写进仓库。

```sh
brew install ffmpeg
python3.11 -m venv .venv
.venv/bin/python -m pip install -r catus-server/requirements.txt
export NOTES_DIR="$HOME/Documents/Notes/Inbox"
mkdir -p "$NOTES_DIR"
export OPENAI_BASE_URL="https://api.openai.com/v1"
export TRANSCRIBE_MODEL="gpt-4o-transcribe"
export POLISH_MODEL="gpt-4.1-mini"
read -rs 'OPENAI_API_KEY?API key: '
echo
export OPENAI_API_KEY
.venv/bin/python catus-server/server.py
```

保持此终端运行。重启后需要在新终端重新设置环境变量。可以换成自己账号可用的模型。服务端要求提供 `/audio/transcriptions` 和支持 JSON 输出的 `/responses` 两个接口。

### 配置 HTTPS 并配对手机

服务只监听 `127.0.0.1:19147`。手机需要能访问、且证书受系统信任的 HTTPS 地址。已有反向代理时，将专用域名指向该端口，允许上传较大的请求体。服务单次最多接收 512 MiB 的音频。

例如在同一台机器使用 Caddy，把下方示例域名换成你控制的域名，确保手机能解析和访问它，并为它配置有效证书。将以下站点加入 Caddyfile 并启动或重载 Caddy。

```caddyfile
notes.example.org {
    reverse_proxy 127.0.0.1:19147
}
```

在另一个终端回到仓库根目录，手机通过 USB 连接 Mac。将命令中的域名换成刚配置的地址。

```sh
python3.11 catus-server/pair.py https://notes.example.org
```

第一次启动服务会生成 `catus-server/data/device.token`。服务在另一台机器时，请通过安全渠道将该文件临时复制到 Mac，配对命令加上 `--token-file 文件路径`。模型密钥只保留在服务端。配对结束后关闭 USB 调试。

### 试一条录音

从录音机分享一条短录音到「Catus Drop」。在应用里查看状态，完成后打开笔记目录。笔记文件名包含日期和标题，属性记录来源文件、录音或拍摄时间和模型。正文只放润色稿，能判断的指代直接理顺，不另列疑点或附原始逐字稿。

编辑 [prompt.txt](catus-server/prompt.txt) 即可调整新任务的写作风格。保留 `{来源类型}` 占位符及 `title`、`content` 两个 JSON 字段。同类音频重复提交会返回已有任务。

## 故障排查与维护

- 找不到 Mac 时，检查两端是否在同一局域网、路由器是否隔离客户端、Mac 是否允许 TCP 49623 入站
- 读取授权过期时，从相册重新分享原文件。Mac 会保留未完成的片段最多 7 天
- 直连结束后若未自动恢复网络，请手动连回原 Wi-Fi
- 任务失败时先检查模型权限、HTTPS 证书、反向代理上传限制和笔记目录写入权限，再在应用中点重试
- 接收端把证书、配对凭据、日志和暂存文件放在 `~/Library/Application Support/CatusDrop/`
- 转写服务成功后删除临时音频和草稿，保留任务数据库。失败任务保留中间文件用于重试
- 如需更新，保留本机 `.tools/home/catus-debug.jks`，重新构建并覆盖安装，再运行 Mac 安装命令
- 当前采用可调试的本地构建完成 USB 配对。不要分发自己的签名文件、配对凭据、数据库、日志或带个人信息的截图
- 停用接收端前等传输完成，再执行下方命令。已收到的文件和配对资料会保留

```sh
launchctl bootout "gui/$(id -u)/io.catusdrop.receiver"
rm "$HOME/Library/LaunchAgents/io.catusdrop.receiver.plist"
```

## 开发验证

```sh
bash catus-android/tests/check-apk.sh
python3.11 -m unittest discover -s catus-mac
.venv/bin/python -m unittest discover -s catus-server
```

转写测试用 FFmpeg 生成短音频，模拟模型返回，不需要真实 API 密钥。Mac 测试用临时目录和模拟网络，不会切换当前 Wi-Fi。

本项目采用 [MIT 许可证](LICENSE)。
