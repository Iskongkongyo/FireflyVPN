# 流萤加速器（FireflyVPN）

<p align="center">
  <img src="./images/firefly.jpg" width="108" alt="FireflyVPN Logo">
</p>

<p align="center">
  基于 sing-box 的 Android VPN 客户端，专注于节点管理、智能分流、网络测试与稳定连接。
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-7.0%2B-3DDC84" alt="Android 7.0+">
  <img src="https://img.shields.io/badge/Kotlin-1.9.21-7F52FF" alt="Kotlin">
  <img src="https://img.shields.io/badge/UI-Jetpack%20Compose-4285F4" alt="Jetpack Compose">
  <img src="https://img.shields.io/badge/Core-sing--box-28A745" alt="sing-box">
  <img src="https://img.shields.io/badge/License-GPLv3-orange" alt="GPLv3">
</p>

<p align="center">
  <a href="#preview">界面预览</a> ·
  <a href="#features">主要功能</a> ·
  <a href="#quick-start">快速开始</a> ·
  <a href="#client-config">客户端配置</a> ·
  <a href="#backend">后端与 Crypto V2</a> ·
  <a href="#security">安全与隐私</a> ·
  <a href="#structure">项目结构</a> ·
  <a href="#docs">相关文档</a>
</p>

> [!IMPORTANT]
> 本项目为非营利开源作品，与米哈游（HoYoverse）无关。使用项目时请遵守所在地法律法规。

<a id="preview"></a>
## 🖼️ 界面预览

<p align="center">
  <img src="./images/1.jpg" width="23%" alt="主界面">
  <img src="./images/2.jpg" width="23%" alt="节点列表">
  <img src="./images/3.jpg" width="23%" alt="工具界面">
  <img src="./images/4.jpg" width="23%" alt="设置界面">
</p>

<a id="features"></a>

## ✨ 主要功能

- 支持 VLESS、VMess、Trojan、Hysteria2、AnyTLS、TUIC、Naive、WireGuard、Shadowsocks、SOCKS4/5 与 HTTP(S)。
- 支持全局代理和智能分流，并提供中国域名/IP、广告拦截及 QUIC 规则管理。
- 提供订阅分组、内置线路、收藏、剪贴板导入、二维码导入、去重和核心配置校验。
- 支持 TCPing、URL Test、上下行测速、流媒体解锁检测、出口 IP 查询和自动择优。
- 支持分应用代理、IPv6、局域网绕过、局域网 HTTP/SOCKS5 代理及多种 TUN 实现。
- VPN 出口异常时可自动复核、刷新节点并按地址与名称匹配原节点重连。
- Hysteria2 上下行带宽可手动设置，也可通过直连测速生成自适应建议。
- 提供运行日志、远程公告、应用内更新、深色模式和 VPN 实时流量通知。

<a id="tech-stack"></a>
## 🧰 技术栈

| 模块 | 实现 |
| --- | --- |
| 客户端 | Kotlin、Jetpack Compose、MVVM、Coroutines |
| VPN 核心 | sing-box / libbox |
| 网络 | OkHttp、Retrofit、Gson |
| 数据 | Room + SQLCipher、DataStore |
| 扫码 | CameraX、ML Kit |
| 后端 | Cloudflare Workers、TypeScript、Hono、D1、KV |
| 安全下发 | P-256 ECDH、HKDF-SHA256、AES-256-GCM |

当前构建目标为 Android 7.0（API 24）及以上，compile/target SDK 为 35，仅输出 arm64-v8a 和 armeabi-v7a。

<a id="quick-start"></a>
## 🚀 快速开始

### 环境

- Android Studio 2024.1.1 或更新版本
- JDK 17
- Android SDK 35
- NDK 25.1.8937393
- CMake 3.22.1
- libbox.aar

### 构建

~~~bash
git clone https://github.com/OWNER/REPOSITORY.git FireflyVPN
cd FireflyVPN
~~~

将与你的 sing-box 版本及目标 ABI 匹配的 libbox.aar 放入：

~~~text
app/libs/libbox.aar
~~~

Debug 构建使用 Android 默认调试签名。

~~~bash
# Linux / macOS
./gradlew assembleDebug

# Windows
.\gradlew.bat assembleDebug
~~~

APK 输出位于 app/build/outputs/apk/。如需为 Release 构建签名，请在本机创建项目根目录的 `keystore.properties`，并把签名库存放在仓库外：

~~~properties
storeFile=/path/to/your-release-key.jks
storePassword=your-store-password
keyAlias=your-key-alias
keyPassword=your-key-password
~~~

Gradle 会读取签名证书并将 SHA-256 写入 Release 构建，启动时由 Native 层校验。没有签名配置时，Gradle 输出未签名的 APK；使用外部工具签名时，可在构建前用 `FIREFLY_RELEASE_CERT_SHA256` 指定签名证书的 64 位十六进制 SHA-256。

~~~bash
./gradlew assembleRelease
~~~

<a id="client-config"></a>
## ⚙️ 客户端配置

常用修改入口：

| 内容 | 文件 |
| --- | --- |
| 后端 API 地址 | 构建环境变量 `FIREFLY_API_BASE_URL` |
| Android 应用 ID | 构建环境变量 `FIREFLY_APPLICATION_ID` |
| 启动画面、网络测试地址 | app/src/main/java/org/example/fireflyvpn/AppConfig.kt |
| 版本号、目标 SDK、ABI | app/build.gradle.kts |
| 主题颜色与排版 | app/src/main/java/org/example/fireflyvpn/ui/theme/ |
| 规则定义与下载源 | app/src/main/java/org/example/fireflyvpn/rules/data/RuleRegistry.kt |
| 用户设置与默认值 | app/src/main/java/org/example/fireflyvpn/data/repository/SettingsRepository.kt |

客户端默认使用保留域名 `https://api.example.invalid`。构建前把 `FIREFLY_API_BASE_URL` 设为自建后端的 HTTPS 源地址，客户端会据此派生 bootstrap、订阅目录和用量上报路径。默认应用 ID 为 `org.example.fireflyvpn`。

<a id="backend"></a>
## 🔐 后端与 Crypto V2

后端位于 [backend](./backend/)，客户端使用纯匿名设备身份，不提供邮箱或密码登录。

核心流程：

1. 从 GET /api/v2/bootstrap 获取公告、更新、公开设置及加密协议版本。
2. 首次安装生成设备 ID 与 P-256 密钥对，并通过 POST /api/v2/devices/enroll 注册。
3. 携带 Device Token 获取 /api/v2/subscriptions 安全目录。
4. 使用一次性 Challenge 获取 Crypto V2 加密正文，在本机完成解密与完整性校验。
5. VPN 会话结束后幂等上报流量；失败报告保留在本地，后续自动重试。

客户端只接受 P256-HKDF-SHA256-A256GCM，不会降级到旧版订阅加密。设备凭据和安全订阅请求均限制在配置的 Worker 同源地址。

后端开发、部署和完整接口说明：

- [Node.js 后端部署说明](./backend/nodejs/DEPLOY_NODE.md)
- [Cloudflare Worker 后端部署说明](./backend/worker/README.md)
- [API 契约](./backend/nodejs/API.md)

<a id="security"></a>
## 🛡️ 安全与隐私

- 设备私钥由 Android Keystore 保护，服务端只保存设备公钥和 Token 哈希。
- 本地节点数据库使用 SQLCipher 加密。
- 订阅正文采用每设备 Crypto V2 加密，并校验 Challenge、AAD、订阅 ID 和有效期。
- 规则更新先校验再原子替换，失败时保留当前可用版本。
- VPN 启动及节点导入前通过 sing-box 检查配置。
- 应用日志会脱敏，不记录完整节点链接、密码、Token、密钥或生成后的 sing-box 配置。
- StringFog、Native 签名校验和代码压缩只能提高篡改成本，不能代替服务端鉴权。

请勿提交签名文件、keystore.properties、Cloudflare Secret、.dev.vars 或其他生产凭据。

<a id="structure"></a>
## 🗂️ 项目结构

~~~text
├── app/                         Android 客户端
│   └── src/main/
│       ├── java/org/example/fireflyvpn/
│       │   ├── data/            数据模型、数据库与设置
│       │   ├── network/         API、订阅、测速与诊断
│       │   ├── rules/           规则管理
│       │   ├── service/         VPN 与 libbox 生命周期
│       │   ├── ui/              Compose 页面与组件
│       │   └── util/            配置生成、加密及通用工具
│       ├── assets/rule-sets/    内置 SRS 规则
│       ├── cpp/                 Native 签名校验
│       └── jniLibs/             UnlockTests 原生库
├── backend/nodejs/              Node.js / SQLite 后端
├── backend/worker/              Cloudflare Workers 后端
└── images/                      README 图片
~~~

<a id="testing"></a>
## 🧪 测试

~~~bash
# Android 单元测试与构建
./gradlew testDebugUnitTest
./gradlew assembleDebug

# 在 backend/nodejs 或 backend/worker 目录运行
npm ci
npm run typecheck
npm test
~~~

涉及 VPN、TUN、Android Keystore、二维码或 Native 库的功能，还应在真机上验证。

<a id="docs"></a>
## 📚 相关文档

| 文档 | 用途 |
| --- | --- |
| [Node.js API](./backend/nodejs/API.md) | Node.js 版 /api/v2 接口契约 |
| [Worker API](./backend/worker/API.md) | Worker 版 /api/v2 接口契约 |

<a id="license"></a>
## 📜 开源协议

本项目基于 [GNU General Public License v3.0](./LICENSE) 开源。第三方组件遵循各自许可证：

- [SagerNet/sing-box](https://github.com/SagerNet/sing-box)
- [UnlockTests](https://github.com/oneclickvirt/UnlockTests)
- [Jetpack Compose](https://developer.android.com/jetpack/compose)

<a id="thanks"></a>
## 💖 致谢

感谢以下开源项目与社区为 FireflyVPN 提供的重要基础与灵感：

- [sing-box](https://github.com/SagerNet/sing-box) —— 提供强大、现代的代理核心能力。
- [UnlockTests](https://github.com/oneclickvirt/UnlockTests) —— 提供流媒体与网络解锁检测能力。
- [Jetpack Compose](https://developer.android.com/jetpack/compose) 与 Android / Kotlin 开源生态 —— 为客户端界面与开发体验提供支持。
- 感谢所有提交 Issue、反馈建议、参与测试和贡献代码的用户与开发者。

> 每一份反馈与贡献，都在让 FireflyVPN 变得更好。✨

