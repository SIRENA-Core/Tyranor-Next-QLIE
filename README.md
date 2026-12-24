# Tyranor-Next-QLIE

为 [`Tyranor-Next`](https://github.com/SIRENA-Core/Tyranor-Next)（下称 TYN）提供 **QLIE** 引擎（FilePack `.pack` 封包）的 Android 无界面外置宿主 APK。引擎内核基于 Rust 实现，源自 [`AAAA1111-Lab/CrySirror`](https://github.com/AAAA1111-Lab/CrySirror)（基于 `qlie-perf` 的 QLIE 专属深度裁剪构建）。

当前版本为 `0.1.0`（`versionCode 1`）。

| | |
| --- | --- |
| 引擎 | **QLIE**（FilePack 1.0 / 2.0 / 3.0 / 3.1，ABMP7 / 10 / 11 / 12，EVB） |
| 维护 | [SIRENA-Core](https://github.com/SIRENA-Core)（Tyranor-Next 外置模块） |
| 宿主包名 | `com.tyranor.next.qlie` |
| 入口 Action | `com.tyranor.next.qlie.action.RUN` |
| 内核来源 | [`AAAA1111-Lab/CrySirror`](https://github.com/AAAA1111-Lab/CrySirror)（`libcrysirror_mobile.so`，基于 `qlie-perf` 性能与兼容优化的 QLIE-only 裁剪构建） |
| ABI | `arm64-v8a`（可通过 `-PcrysirrorAbis` 扩展） |
| 系统要求 | Android 9.0+（`minSdk 28`），`targetSdk 36` |
| 开源许可 | MPL-2.0（承袭上游 CrySirror） |

## 仓库结构

工作区已完整移除所有非 QLIE 引擎、桌面/主机平台壳与冗余资源，仅保留 QLIE 运行与 Android JNI 宿主所需的 26 个最小化 crate：

```text
Tyranor-Next-QLIE/
├── crates/
│   ├── crysirror-qlie/          # QLIE 剧本、对象呈现、渲染与等待语义适配
│   ├── crysirror-formats-arc/   # FilePack 1.0–3.1 / ABMP7,10–12 / EVB 与 DPNG/PNG16/JPEG/WebP/BMP/DDS/TGA 解码
│   ├── crysirror-runtime/       # 共享运行时、时间与画布图像管线
│   ├── crysirror-scene/         # 场景图层、动画、UI 与覆盖依赖
│   ├── crysirror-wgpu/          # Vulkan / GLES wgpu 渲染管线、VkPipelineCache、StoredByte 合成与转场
│   ├── crysirror-shaders/       # 仅保留 QLIE 所需的 7 个 WGSL 着色器
│   ├── crysirror-image/         # 仅保留 QLIE 使用的 19 项图像滤镜、遮罩与色表
│   ├── crysirror-asset/         # 仅保留 QLIE TQMO 3D 网格解析
│   ├── crysirror-audio/         # CPAL + Symphonia + Opus + 纯 Rust FDN 混响/合唱/回声与音频解码池
│   ├── crysirror-video/         # Ogg/Theora (decoder-only) / IMOAVI / WMV / MPEG / AVI / MP4 / WebM 视频解码
│   ├── crysirror-text/          # CJK 排版、红宝石注音、字形光栅化与 IME 文本输入
│   ├── crysirror-launch/        # 仅保留 QLIE 探测与本地直挂载启动引导
│   ├── crysirror-desktop/       # 无窗口嵌入式会话入口（embedded::Options）
│   └── crysirror-mobile/        # Android JNI 导出（libcrysirror_mobile.so，7 个原生符号）
├── platform/android/
│   ├── app/src/main/java/
│   │   ├── com/tyranor/next/qlie/   # 协议入口、设置解析、字体/SystemData 暂存、:game 播放器与悬浮控制面板
│   │   └── org/crysirror/player/    # Native JNI 桥（类名与 so 导出符号绑定）
│   ├── app/src/main/res/            # 英 / 中 / 日三语言文案
│   └── tests/                       # 纯 JVM 契约与手柄数学单测
├── SUPPORTED-WORKS.md               # QLIE 已测样本清单
└── LICENSE
```

## 与上游的关系

本仓库基于 [`AAAA1111-Lab/CrySirror`](https://github.com/AAAA1111-Lab/CrySirror) 维护，保留 **MPL-2.0** 协议，在 `qlie-perf` 性能与兼容修复基线上完成非 QLIE 源码与编译依赖的深度裁剪，并将 `platform/android/` 打包为无桌面入口的 Tyranor-Next 外置宿主 APK。上游通用修复按需回馈至 CrySirror，TYN 专属壳层留在本仓库维护。

## 与 Tyranor-Next 的启动契约

宿主不注册桌面启动器图标（无 `MAIN` / `LAUNCHER`），仅接受 TYN 的显式拉起，并在独立 `:game` 进程中运行游戏。

| 字段 | 约定值 / 说明 |
| :--- | :--- |
| 包名 / `applicationId` | `com.tyranor.next.qlie` |
| 启动 Activity（`exported=true`） | `com.tyranor.next.qlie.QlieLaunchActivity`（`excludeFromRecents=true`，`taskAffinity=""`） |
| 运行 Activity（`exported=false`） | `com.tyranor.next.qlie.QliePlayerActivity`（`process=":game"`，`launchMode="singleTask"`） |
| Intent Action | `com.tyranor.next.qlie.action.RUN` |
| `com.tyranor.next.extra.PROTOCOL_VERSION` | `int`，当前为 `1` |
| `com.tyranor.next.extra.ENGINE` | `string`，固定 `"qlie"` |
| `com.tyranor.next.extra.GAME_ID` | `string`（可选），主 App 游戏库条目标识（用于日志脱敏索引，并在携带 `EXIT_TOKEN` 时作为退出回执配对键） |
| `com.tyranor.next.extra.GAME_NAME` | `string`（可选），显示标题（上限 200 字符） |
| `com.tyranor.next.extra.GAME_DIR` | `string`（必填），共享存储中的游戏根目录绝对路径（拒绝 `..`、控制字符、`Android/data` 与 `Android/obb`） |
| `com.tyranor.next.extra.SETTINGS_JSON` | `string`（可选），UTF-8 扁平 JSON 引擎配置（上限 32 KiB），见下表 |
| `com.tyranor.next.extra.LOCALE` | `string`（可选），BCP 47 语言标签（如 `zh-CN` / `ja` / `en`），用于宿主提示弹窗与局内控制面板 |
| `com.tyranor.next.extra.EXIT_TOKEN` | `string`（可选），TYN 受管理启动时生成的随机退出回执令牌（1–128 字符 `[A-Za-z0-9_-]`），与 `EXIT_CALLBACK_PACKAGE` 成对使用 |
| `com.tyranor.next.extra.EXIT_CALLBACK_PACKAGE` | `string`（可选），接收退出回执的 TYN 包名（仅接受 `com.tyranor.next` 或 `com.tyranor.next.*`）；宿主在引擎会话彻底停止、启动取消失败或切游戏确认旧 `:game` 退出后发送显式 `com.tyranor.next.action.EXTERNAL_LAUNCH_EXITED` 广播 |

### 下发设置项（`SETTINGS_JSON`）

JSON 缺失、损坏或超限时回退全部默认值；单个字段类型不符或未知键会安全忽略。

| JSON 键 | 类型 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `externalSaveRedirect` | `boolean` | `true` | 开启时将存档写入 `<GAME_DIR>/SaveData/`（沿用已有大小写目录名）并接入 TYN 统一存档管理；关闭时写入宿主私有目录 |
| `unlockGalleryLogs` | `boolean` | `false` | 临时解锁鉴赏：仅在内存中解锁 CG / 场景鉴赏日志，不改写磁盘存档 |
| `pcSystemDataFile` | `string` | `""` | 仅在开启 `unlockGalleryLogs` 时生效：由 TYN 通过 SAF 选中的 PC 版 `SystemData.dat`（`IMOSYSDATA12`，≤ 32 MiB）共享存储路径，仅在内存中只读叠加；留空时仅执行日志解锁，不自动读取游戏目录内 `pcsavedata/` |
| `audio` | `boolean` | `true` | 启用或静音游戏音频（`false` 时向内核传 `muted=true`） |
| `floatingControls` | `boolean` | `true` | 是否显示局内 `···` 悬浮球控制入口；关闭时隐藏悬浮球与虚拟手柄、使用直接触控，仍可通过系统返回键双击退出 |
| `fontFile` | `string` | `""` | 自定义字体在 `/storage/` 共享存储中的绝对路径（≤ 32 MiB，支持 TTF/OTF/TTC）；留空或校验失败时回退内置默认字体 |

> 当 `floatingControls` 为 `true` 时，触控 / 模拟鼠标模式切换、虚拟手柄显隐与外接手柄按键映射保留在局内悬浮球面板（`PlayControls`）中即时切换。

## 在 Tyranor-Next 中使用

请使用已接入 QLIE 外置模块的 Tyranor-Next 版本：

1. 从本仓库正式 Release 安装 `Tyranor-Next-QLIE.apk`，或在 TYN「引擎页 → GAL → QLIE」下载与检查更新。
2. 在 TYN 中扫描游戏目录：根目录或 `GameData/` 子目录下存在通过末尾 28 字节 `FilePackVer1.0`–`FilePackVer3.1` 尾标校验的 `.pack` 封包，即自动识别为 QLIE（TYN 不维护作品清单）。
3. 首次启动时按提示授予存储权限（Android 11+ 为「所有文件访问」，Android 9–10 为存储读写权限），授权后返回即可进入游戏。
4. 在 TYN 全局设置或单游戏设置中修改的引擎项会在下次启动时生效。若同一游戏仍在 `:game` 后台存活且目录/字体/设置均未变化，会直接回到原画面；任一参数变化则会重启 `:game` 进程以应用新配置。

### 存档位置与迁移

- **默认（`externalSaveRedirect = true`）**：存档直接落盘在 `<游戏目录>/SaveData/`（若目录内已有不同大小写的 `savedata` 等则沿用原名），可在 TYN「存档管理」中导入、导出、删除与 WebDAV 同步；首次切换到该模式时，宿主会自动将此前保存在私有目录的旧存档单向迁移至 `SaveData/`（不覆盖已有同名文件）。若目标目录不可写或存在同名普通文件冲突，宿主会回退到私有目录以防丢档。
- **关闭（`externalSaveRedirect = false`）**：存档与着色器管线缓存均保存在宿主私有目录 `filesDir/games/<hash>/`，TYN 侧不介入文件管理。

## 兼容与验证状态

- **引擎内核实测**：基于同批 QLIE 兼容与性能优化在 Android `arm64-v8a` 真机完成多部作品实测，具体覆盖情况见 **[已测样本清单](SUPPORTED-WORKS.md)**。
- **外置宿主壳验证**：`com.tyranor.next.qlie` 协议解析、`:game` 生命周期、字体与 `SystemData.dat` 暂存均已通过纯 JVM 单元测试、Rust QLIE 核心单测、7/7 JNI 符号校验与 Debug/Release APK 构建。

## 本地构建与调试

前置依赖：

- Rust stable（含 `aarch64-linux-android` target）与 [`cargo-ndk`](https://github.com/bbqsrc/cargo-ndk)
- JDK 17
- Android SDK（`compileSdk 36`、对应 `build-tools` 与 NDK r27+）
- Gradle 9.x（AGP `9.0.0`）

```bash
# 1. 编译 Android 原生运行库（arm64-v8a）
cargo ndk --link-libcxx-shared -t arm64-v8a -P 28 \
  -o target/platform/android/jniLibs \
  rustc --release -p crysirror-mobile --lib --crate-type cdylib -- -l dylib=c++_shared

# 2. 运行纯 JVM 契约与手柄数学单测
mkdir -p target/host-tests
javac -encoding UTF-8 -d target/host-tests \
  platform/android/app/src/main/java/com/tyranor/next/qlie/QlieContract.java \
  platform/android/app/src/main/java/com/tyranor/next/qlie/QlieSettings.java \
  platform/android/app/src/main/java/com/tyranor/next/qlie/QlieLaunchRequest.java \
  platform/android/app/src/main/java/com/tyranor/next/qlie/QlieRunningGame.java \
  platform/android/app/src/main/java/com/tyranor/next/qlie/ControllerMath.java \
  platform/android/tests/QlieHostContractTest.java \
  platform/android/tests/ControllerMathTest.java
java -cp target/host-tests com.tyranor.next.qlie.QlieHostContractTest
java -cp target/host-tests com.tyranor.next.qlie.ControllerMathTest

# 3. 打包宿主 APK
gradle -p platform/android :app:assembleDebug :app:assembleRelease
```

安装后可通过 `adb` 模拟 Tyranor-Next 启动协议进行调试：

```bash
adb shell am start -a com.tyranor.next.qlie.action.RUN \
  -n com.tyranor.next.qlie/com.tyranor.next.qlie.QlieLaunchActivity \
  --ei com.tyranor.next.extra.PROTOCOL_VERSION 1 \
  --es com.tyranor.next.extra.ENGINE qlie \
  --es com.tyranor.next.extra.GAME_DIR /storage/emulated/0/Games/<game_dir> \
  --es com.tyranor.next.extra.GAME_NAME "<title>" \
  --es com.tyranor.next.extra.LOCALE zh-CN \
  --es com.tyranor.next.extra.SETTINGS_JSON '{"externalSaveRedirect":true,"unlockGalleryLogs":false,"pcSystemDataFile":"","audio":true,"floatingControls":true,"fontFile":""}'
```

## 开源许可

本仓库与上游 `CrySirror` 原创代码均遵循 **MPL-2.0** 协议（见 [LICENSE](LICENSE)）；第三方组件与编解码库保留各自原有许可。本仓库不包含任何商业游戏本体、封包或存档资源，仅用于运行用户合法持有的游戏数据。
