# SyncInput

局域网内电脑和手机之间的实时同步输入框。支持文字和图片的双向同步。

## 运行

双击 `syncinput.exe` 打开内置界面。启用远程模式后，桌面端直接连接设置中的 WebSocket 服务器，无需在电脑上监听 HTTP 端口。

启用「开机自启」后，Windows 登录时会通过 `syncinput.exe --tray` 静默启动，后台仍会同步。单击系统托盘中的 SyncInput 图标即可显示窗口。

关闭远程模式后，程序启动局域网服务。手机连同一 WiFi 后扫描二维码或浏览器访问显示的 IP 地址即可连接。切回远程模式会关闭局域网服务并断开局域网客户端。

局域网模式默认使用 TCP 端口 5200。如果端口被占用或被 Windows 保留，程序会尝试 15200，仍不可用时由系统分配空闲端口。地址变化后，请用手机重新扫码或输入窗口显示的完整地址。

## 截图

![SyncInput 截图](screenshot.png)

## 致谢

- 应用图标：箭头 方向 旋转 同步图标 by Colourcreatype on [Icon-Icons.com](https://icon-icons.com/zh/authors/1173-colourcreatype)
- 图钉图标 by Ant design on [Icon-Icons.com](https://icon-icons.com/zh/authors/1350-ant-design)
- 月亮图标：天气预报 月 晚的天空图标 by icon lauk on [Icon-Icons.com](https://icon-icons.com/zh/authors/671-icon-lauk)
- 太阳图标：天气预报 热的太阳 天图标 by icon lauk on [Icon-Icons.com](https://icon-icons.com/zh/authors/671-icon-lauk)
- 聊天图标：气囊 聊天室 对话 讲话图标 by Icon-Icons (Carlos) on [Icon-Icons.com](https://icon-icons.com/zh/authors/115-icon-icons-carlos)
