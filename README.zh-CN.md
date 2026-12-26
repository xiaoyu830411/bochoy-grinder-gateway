# Bochoy Grinder Gateway

[English](README.md) · [代码仓库](https://github.com/xiaoyu830411/bochoy-grinder-gateway) · [Stable 1.0.0 发布页](https://github.com/xiaoyu830411/bochoy-grinder-gateway/releases/tag/bochoy-grinder-gateway-stable-1.0.0)

Bochoy Grinder Gateway 是一个面向 Bochoy CRYSTAL 的独立单磨豆机 Bluetooth-to-HTTP 网关。它持有物理 BLE 连接，并通过一个经过身份认证、具有版本号的 HTTP 契约提供高层操作，不绑定特定宿主应用或客户端包。

项目包含：

- `contract/`：权威 OpenAPI 1.1.0 文档、线上 `contractVersion: 1` JSON Schema、HTTP/设备测试向量、通用契约客户端和契约测试。
- `rust/`：`bochoy-gateway` 服务、CLI、嵌入式操作界面、SQLite 持久化、诊断和原生 `btleplug` 适配器。
- `android/`：Android API 26+ 应用、前台服务、设备端操作界面和原生 Android BLE 适配器；应用 ID 为 `com.yanglinkui.bochoy.grinder.gateway`。
- `tools/release/`：Android 第三方声明输入、生成器测试和发布元数据测试，不是应用与客户端的联合发布构建器。
- `.github/workflows/build-release.yml`：手动触发的 Windows、Linux 原生测试、构建和打包任务。

构建和测试本项目不需要任何外部客户端源码。

## Stable 1.0.0

公开发布名称和 Git 标签为 `bochoy-grinder-gateway-stable-1.0.0`。各组件使用的版本字段有意保持独立：

| 项目 | 值 |
| --- | --- |
| Rust 包和 CLI | `1.0.0` |
| Android `versionName` | `1.0.0` |
| Android `versionCode` | `2` |
| OpenAPI 文档 | `1.1.0` |
| 线上 `contractVersion` | `1` |

稳定的公开接口是由 `contract/openapi.yaml` 及其 Schema 定义的认证 HTTP 契约；Rust 和 Android 内部 API 不是稳定的库接口。OpenAPI 文档和线上契约有独立的兼容性演进序列，不需要与应用发布版本号相同。

GitHub Release 提供源码包、正式签名的 Android APK 以及以下 Rust 原生包：

- `bochoy-grinder-gateway-1.0.0-android.apk`：Android API 26+，`versionName` 为 `1.0.0`，`versionCode` 为 `2`；
- `bochoy-gateway-1.0.0-aarch64-apple-darwin.tar.gz`：Apple Silicon macOS；
- `bochoy-gateway-1.0.0-x86_64-unknown-linux-gnu.tar.gz`：使用 glibc 和 D-Bus 的 x86-64 Linux；
- `bochoy-gateway-1.0.0-x86_64-pc-windows-msvc.zip`：使用 MSVC 的 x86-64 Windows；
- `SHA256SUMS`：Android APK 和三个原生包的 SHA-256 校验值。

Linux 还需要 BlueZ、`libdbus-1.so.3`、可用的 Bluetooth 适配器，以及适当的 D-Bus/Bluetooth 权限。Windows 可能需要 Microsoft Visual C++ 运行库。这些都是原生构建，不是通用静态二进制；本次不提供 ARM Windows 或 ARM Linux 包。

Android APK 使用新建的长期发布签名身份签名，证书 SHA-256 指纹记录在发布说明中。私钥和密码不包含在 Git 或发布资产内，后续更新必须沿用同一签名身份。已安装不同签名的 Debug 版本时，通常需要先卸载再安装此 APK；卸载会删除应用本地状态，并需要重新配置。

## 安全边界

网关有意不提供任意 GATT 写入代理。公开的高层操作只有 `discover`、`bind`、`loadParameters`、`smartStart`、`stop` 和 `recheck`。

- HTTP `202` 表示操作已持久化受理，不表示机械动作已经完成；必须查询返回的操作以获得最终状态。
- Parameter Loading 需要完整的目标、电机和进给参数以及新鲜读回；Smart Start 需要当前 Ready 修订号，并重新检查空闲状态和参数。
- Stop 可以越过普通队列，但未知或过期状态绝不授权盲目写入 BOOT4；结果未知的写入只通过读取恢复，不会自动重放。
- 默认监听地址为 `127.0.0.1:18080`。明文 HTTP 仅用于回环地址或明确可信的局域网；不可信网络需要通过适当的 TLS 反向代理提供服务。
- Bearer 令牌不得出现在 URL、日志、Shell 参数、源码或普通 JSON 输出中。软件 Stop 不能替代断电或机械急停。

普通自动化测试使用假传输、模拟平台对象或本地 HTTP 测试数据，不会连接真实磨豆机。

## 环境要求

使用预构建 Rust 包时，只需目标操作系统及其 Bluetooth 运行依赖。从源码构建和测试需要：

- Python 3，以及用于契约和 Schema 测试的 PyYAML、`jsonschema`；
- stable Rust 1.85 或更新版本；完整检查还需要 `rustfmt` 和 Clippy；
- 带内置 `fetch` 的 Node.js，用于浏览器测试和通用 HTTP 契约客户端；
- JDK 17 和 Android SDK API 36，用于 Android 测试、Lint 和组装；项目包含 Gradle Wrapper 及其 JAR；
- Linux 上还需要 C 编译器、`pkg-config` 和 D-Bus 开发包（Debian/Ubuntu 为 `libdbus-1-dev`）。

## 运行 Rust 服务

### 使用发布包

解压对应平台的软件包，可选择根据 `SHA256SUMS` 校验，然后在解压目录运行：

```sh
./bochoy-gateway --version
./bochoy-gateway config init
./bochoy-gateway serve
```

Windows 上在解压目录使用 `bochoy-gateway.exe` 或 `.\bochoy-gateway.exe`。预期版本输出为 `bochoy-gateway 1.0.0`。

二进制归档有意保持精简，只包含可执行文件、`LICENSE` 和两份 README。项目相对链接在源码检出目录中有效；使用解压后的二进制包时，请通过上方的仓库地址查看其他链接文件。

### 从源码运行

在 `rust/` 中先初始化一次用户配置，再启动服务：

```sh
cargo run --locked -- config init
cargo run --locked -- serve
```

默认 URL 为 `http://127.0.0.1:18080`。生成的 Bearer 令牌保存在受限的网关配置中，需要通过带外方式提供给每个 HTTP 客户端。嵌入式操作界面位于 `/`；CLI 和界面与外部客户端使用同一认证 HTTP 契约。

监听暴露、完整 CLI 工作流、持久化、诊断和凭据轮换见 `rust/README.md`。

## 构建和使用 Android

将 `JAVA_HOME` 指向 JDK 17，将 `ANDROID_HOME` 指向本地 Android SDK，然后在 `android/` 中运行：

```sh
./gradlew :core:ble:testDebugUnitTest :core:gateway:testDebugUnitTest \
  :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
./gradlew :core:ble:testReleaseUnitTest :core:gateway:testReleaseUnitTest \
  :app:testReleaseUnitTest :app:assembleRelease
```

调试 APK 输出到 `app/build/outputs/apk/debug/app-debug.apk`，仅属于开发产物。Gradle 默认生成的 Release 组装结果仍未签名；发布 APK 由维护者使用本地发布签名身份另行对齐和签名。安装、权限、前台服务、监听暴露和设备端操作流程见 `android/README.md`，公开证书指纹和签名验证记录见 `docs/VERIFICATION.md`。不得提交签名材料。

## 构建并测试全部组件

从项目根目录运行：

```sh
python3 -m unittest discover -s contract/test -p '*_test.py' -v
python3 -m unittest discover -s tools/release -p 'test_*.py' -v

cargo fmt --manifest-path rust/Cargo.toml --all -- --check
cargo clippy --manifest-path rust/Cargo.toml --locked --all-targets -- -D warnings
cargo test --manifest-path rust/Cargo.toml --locked
cargo build --manifest-path rust/Cargo.toml --locked --release
```

还需要运行上一节的两条 Android 命令。完整 Cargo 测试会调用 Node 浏览器测试。Windows/Linux 原生工作流还会安装平台依赖，运行格式检查、严格 Clippy、全部测试、优化构建、`--version`、`--help` 和不使用 BLE 的临时 `config init` 冒烟检查，全部成功后才上传归档。工作流不启动 `serve`，因为没有 Bluetooth 的托管运行器可能在适配器初始化时合理失败。

## 通用 HTTP 契约客户端

`contract/conformance/live_client.js` 是本项目维护的无第三方运行时依赖 Node.js 客户端。给定回环 URL 和测试令牌，它会检查健康状态和线上版本、执行发现与绑定、通过只读复查建立 Ready 参数、加载完整参数、尝试 Smart Start、发送一次明确 Stop、观察最终状态，并执行最后一次只读复查。其证据仅涉及网关 HTTP/设备契约。

如需明确的黑盒测试，Rust 测试目标包含一个默认忽略的启动器，只使用假传输并绑定 `127.0.0.1:18080`。在 `rust/` 中运行：

```sh
cargo test --locked --test generic_client_loopback external_fake_http_service -- --ignored --nocapture
```

看到就绪信息后，在项目根目录的另一个进程中运行：

```sh
BOCHOY_FAKE_DEVICE=1 \
BOCHOY_GATEWAY_URL=http://127.0.0.1:18080 \
BOCHOY_GATEWAY_TOKEN=gateway-external-fake-test-token-0123456789 \
node contract/conformance/live_client.js
```

输出的 URL 和令牌是合成测试值，不是生产凭据。结束后按 Ctrl-C 停止启动器。普通测试不会启动它，生产二进制也没有假设备开关。

## 使用 AI 工具进行二次开发

先阅读 `CONTEXT.md` 中的领域术语和 `CLAUDE.md` 中不可违背的工程规则。可复用的编程助手提示词提供两种语言：

- [English AI development prompt](docs/AI_DEVELOPMENT_PROMPT.md)
- [中文 AI 二次开发提示词](docs/AI_DEVELOPMENT_PROMPT.zh-CN.md)

`AGENTS.md` 为兼容的编程代理提供简短的仓库级入口。每项功能或缺陷修复都必须严格遵循 Red-Green-Refactor：先编写自动化测试并观察预期失败，再以最小实现使测试通过，最后在不改变行为的前提下重构。行为或用法变化时必须同步中英文档。AI 输出需要人工审查，不代表已获准提交、推送、打标签、发布、签名或操作物理设备。

## 验证与限制

`docs/VERIFICATION.md` 记录当前发布检查、早期独立迁移证据、明确出现过的失败以及未执行的检查。原生编译和假传输测试不能证明真实无线电、固件、电机或机械行为。

2026-12-26，维护者在物理 Android 设备上使用 Android 应用连接真实 Bochoy CRYSTAL，手动验证了连接、状态读取、启动、停止和参数调整，均通过，试用过程中未遇到异常。这是维护者报告的手动验证结果，不是自动化测试，也不表示专门执行了断连或异常恢复场景。

上述手动结果不覆盖 Rust 真机行为、Windows/Linux 真实 Bluetooth 行为、所有 Android 版本和厂商生命周期，也不覆盖真实浏览器布局、无障碍和网络行为。已签名 APK 未在物理设备上安装或运行；签名、包信息和对齐检查不会把此前的人工 Android 试用扩展为对这个确切软件包的验证。任何发布产物都不能被描述为已经在未实际测试的硬件上验证安全或可用。

## 声明与许可证

根目录、Contract 和 Android 的第一方 MIT 许可证使用：

```text
Copyright (c) 2026 bochoy-grinder-gateway
```

第三方依赖声明和参考 Bochoy Grinder Android 版权保留在 `android/THIRD_PARTY_NOTICES.md` 与 `tools/release/license_texts/`，不会改归本项目。完整 MIT 许可证见 `LICENSE`。
