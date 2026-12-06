# NSG - 尼康智能GNSS （安卓完整实现）

> English README: [README.md](README.md)

一个 Nikon SnapBridge 的替代方案：通过蓝牙 smart-device 模式，把手机的 GPS 位置持续注入尼康 Z 系列相机，让照片自动带上地理坐标。

本项目在 [hurui200320/nsg](https://github.com/hurui200320/nsg) 的基础上，**完成了安卓端的完整实现**（原作者只提供了安卓 PoC 与 ESP32 方案）。配对协议逆向成果来自 [gkoh/furble](https://github.com/gkoh/furble)。

> 背景：国内销售的相机被强制禁用了内置 GPS，SnapBridge 又存在不稳定、耗电高等问题。这个项目让一台~~闲置的~~安卓手机变成相机的专用 GPS 设备。

> 本仓库在 1.0.1 版本 fork, 之后的版本均使用 LLM (Deepseek V4.1 Flash) 开发, 因为本人对开发安卓不是很懂, 所以无法严格的审核代码, 就不打算向上游提交 Pull Request 了。

- 中文版：[**使用教程**](README.zh-CN.md#%E4%BD%BF%E7%94%A8%E6%95%99%E7%A8%8B)
- English: [**Usage Tutorial**](README.md#usage)

---

## 功能详解

### 1. SnapBridge 设备标识自动恢复（核心特性）

相机一旦和 SnapBridge 配对过，就只接受 SnapBridge 的「设备标识」。本项目通过数学反解，可以自动恢复该标识，让本 App **与 SnapBridge 无缝切换，无需删除任何配对记录**。

恢复算法单独维护在独立项目 [snapbridge-id-extractor](https://github.com/HowenXu/snapbridge-id-extractor) 中（含完整原理说明与代码）。本 App 在「配对新相机」时若检测到相机已有配对记录，会自动调用该算法完成恢复并连接（日志区会实时输出进度）。

### 2. 设备名称自动伪装

App 会自动生成与 SnapBridge 相同格式的设备名称（`Android_机型_四位随机数`），相机端显示的名字风格与 SnapBridge 一致。

### 3. 真实 GPS 注入

- 连接相机后自动开启定位（GPS + 网络定位），实时把经纬度/精度打包成尼康 GEO 载荷写入相机；
- 低功耗策略：按用户设置的时间间隔向相机发送定位。
- 每次发送坐标前才会请求定位信息。

### 4. 后台运行与低耗电

- 前台服务 + `START_STICKY`，任务移除后自动重启；
- 启动时自动检查电池优化豁免并主动申请（保证后台存活）；
- 连接成功后可保持后台运行，按用户设置的间隔或手动发送GNSS坐标；
- 用户选择退出应用后不再在后台运行；

### 5. 已保存相机管理

- 支持保存多台相机；列表支持「连接」「自动提取标识」「设为默认」「删除」；
- 多台相机时可设置「启动时默认连接」的那一台；
- 启动自动连接时，只要服务仍在运行，App 会持续等待所选/默认相机出现并自动重连。

### 6. 界面与本地化

- 主界面分状态区 / 定位区 / 操作区，日志合并到右上角菜单
- 右上角三点菜单进入「设置」页，可对App做一些适当的设置
- 自动跟随系统语言：中文系统显示中文，其他语言显示英文。

### 7. 兼容性

- 最低支持 **Android 7（API 24）**，可放心使用闲置老手机；
- 已实测机型：~~**华为 Mate 40 Pro**、**华为 MatePad Pro 10.8**、~~**OPPO Find X8s**
- 相机实测：**仅实测~~尼康Z7 II~~ 尼康D850 ** ；理论上支持所有 SnapBridge 智能设备模式的~~Z~~相机。
- 目前仅做了蓝牙模式的适配，也就是只支持 Z 卡口微单以及部分带蓝牙功能的末代单反。
- 如遇连接不上等软件 bug 或任何改进建议，请提交 Issue，本人会不定期查看。

---

## 使用教程

### 1. 安装

从 [Releases](https://github.com/bitpacking/nsg/releases) 下载APP安装。首次打开请允许：

- 位置权限，并且需要后台定位权限；
- 蓝牙权限（连接相机）；
- 通知权限（前台服务通知），在应用的通知管理中允许“锁屏通知”；
- 电池优化豁免（系统弹窗里点「允许」）。
- 在应用管理中将耗电行为控制设置为 “完全允许后台行为”（不同品牌的手机选项名称或有不同）
- 在手机应用设置中的“自启动”和“关联启动”中（不同品牌手机选项或有不同），允许App自启动 / 关联启动

> 后台定位权限：如果不给后台定位权限，App 从快捷开关磁贴后台启动时将无法获取到定位。

### 2. 相机已用 SnapBridge 配对过（最常见情况）

1. 打开 App，点「配对新相机」；
2. 列表中选中你的相机；
3. 如果相机已有配对记录，App 会自动解算 SnapBridge 设备标识（日志区会实时显示进度）；
4. 恢复成功后自动连接，状态变为「就绪」；
5. 以后可以直接用「连接已保存相机」快速连接，与 SnapBridge 互切**无需删除配对记录**。

> 如果连接时了现问题，可以尝试删除相机中的配对记录，在手机蓝牙的已连接设备中取消相机蓝牙的配对后再尝试重新连接。

### 3. 全新相机（从未配对）

直接「配对新相机」→ 选中相机 → 按提示在系统弹窗完成蓝牙配对即可。

### 4. 拍照带 GPS

连接成功后（状态「就绪」），相机 LCD 会显示 GPS 图标/坐标，此时拍摄的照片 EXIF 会包含位置信息。

### 5. 后台使用

连接后可以退回桌面，App 会以前台服务方式保持连接并持续注入 GNSS 坐标信息，划掉 App 后 App 会在后台自启动， 前提是系统设置中允许本 App 自启动，如果要退出 App 的话，请在 App 中选择退出 App。

对于某些手机, 当划掉App时会杀掉所有进程(forceStopPackage), 包括前台任务, 此时 App 在后台无法运行, 可以在桌面多任务界面中锁定 App 以避免 App 被划掉, 也可以通过 快捷开关 中的磁贴(Tile) 拉起 App, 此时 App 会在通知栏中弹出前台通知, 且在多任务界面中不会出现, 就可以避免不小心划掉.

### 6. 设置

右上角 `⋮` → 「设置」：

- **提示与发送**: 当成功发送坐标后手机会播放提示音；用户可以选择自动发送间隔；
- **蓝牙扫描与电量**: App在蓝牙连（比如相机关机）后会持续扫描连接相机蓝牙，此选项设置当电量低于某个数值时相机不再扫描。

高级设置（一般无须更改）：

- **相机端设备名**：相机显示的控制器名称（默认自动生成，一般无需改）；
- **固定设备标识**：SnapBridge 的完整 16 位设备标识。自动恢复成功后会自动填入，一般无需手动改。

说明：如果你使用 ESP32 无经典蓝牙的版本（如 ESP32S3）连接相机，可以在 ESP32 中指定设备标识为此处提取到的设备标识，如此就可以让 ESP32 “冒充”手机与相机通信。

---

### 7. 其它说明

~~尼康单反（D850）在开启蓝牙接受 App 推送 GNSS 坐标时似乎相当耗电，因为相机休眠时总是会断开蓝牙，而当蓝牙重新连接时相机会被唤醒（肩屏灯和按钮灯亮起），这可能是耗电快的原因之一。所以优化了手动发送GNSS坐标到相机的体验。~~

相机在进入休眠模式后会断开蓝牙连接，在 BLE 广播的厂商字段的 flags 位标明相机进入休眠模式（deepsleep), 此时重复连接会唤醒相机，为省电计，当前策略更改为当检测到相机处理休眠模式时，为了避免唤醒相机，将不再下发坐标，相机从休眠模式恢复后会正常下发。

如果确实需要唤醒相机的话，可以在设置中打开“相机休眠时唤醒”选项。

另外相机的蓝牙选项中有 “照相机关闭时发送” 的选项，可以在相机关闭时仍然保持蓝牙开启，可按需要设置。


### 8. 版本更新

- v1.0.0
    * 完整的Android实现，作为Nikon SnapBridge的替代方案：通过蓝牙智能设备模式将手机的GPS坐标传入尼康Z系列相机。
    * 可配对新相机，并通过BLE + 经典蓝牙重新连接已保存的相机
    * 通过低功耗前台服务注入真实GPS（GPS + 网络定位）
    * 自动恢复SnapBridge设备ID，因此在本应用与SnapBridge之间切换时无需删除配对记录
    * 双语界面（中文/英文），跟随系统语言
    * 需要Android 7（API 24）及以上；已在华为Mate 40 Pro和华为MatePad Pro 10.8上配合尼康Z7 II测试

- v1.0.1
    * 本地化重构：内联 L10n 替换为标准 Android string resources（res/values + values-zh），跟随系统语言中英切换
    * 其余与 v1.0.0 相同功能基线
    * 使用新密钥签名，因此直接更新可能会出现问题，在安装此版本前先卸载旧版本。

- v1.1.0
    * APP 名称更改为 “尼康智能GNSS / Nikon Smart GNSS”，UI 中 GPS 相关的文案替换为更合适的 GNSS。
    * 为 App 设置图标 （由 ChatGPT Image2 生成）。
    * 重构界面（类似 iOS 版本），主界面使用分区卡片，只保留 “立即发送GNSS坐标” 按钮，其它按钮均收到右上角菜单中。
    * GNSS 定位请求更改为每次发送坐标前才会请求定位信息。
    * 增加发送成功后播放提示音。
    * 可设置自动发送间隔。
    * 蓝牙重连扫描更改为 扫5秒停5秒循环，可设置在低电量时停止扫描，优化单反蓝牙断开后重连逻辑。
    * 新增退出 App 入口，退出后 App 不再自启动。
    * 通知栏“断开连接”按钮更改为“立即发送”按钮，新增“退出应用”按钮。

- v1.2.0
    * 优化连接相机的稳定性。
    * 识别相机休眠，在相机休眠时为避免唤醒相机，将不再下发GNSS数据（可设置）。
    * 读取电池电量，并在横幅通知中显示。
    * 在设置中显示 App 版本号。
    * 连接时读取相机名称，序列号，固件版本，型号并在日志中输出。
    * 添加快捷设置磁贴“发送GNSS”，可以添加到系统快捷设置区域中快速使用。
    * 增加相机时间校准功能。
    * 修复一些问题

- v1.2.1
    * 为相机时间校准功能增加反馈。
    * 优化和修复了一些问题。

- v1.2.2
    * 新增连接相机后立即更新一次GNSS数据，可在设置中开关。
    * 连接新相机时未安装 SnapBridge 时改为新设备配对（相机需要打开连接新设置界面）。
    * 优化相机睡眠时唤醒的相关内容。
    * 其它一些优化。

## 已知问题

- 目前仅做了蓝牙模式的适配，也就是只支持 Z 卡口微单以及部分带蓝牙功能的末代单反（D850）。
- **不要清除 SnapBridge 的数据或重装它**：否则它会重新生成设备标识，需要重新「自动提取」一次；
- 尼康相机 LCD 上的坐标显示存在固件级小数显示 bug（如 `51.002'` 显示成 `51.2'`），但写入照片 EXIF 的坐标是正确的（详见原项目说明）。
- ~~软件没有做图标~~，我很懒得搞，等一位愿意贡献的有缘人可以直接给我发 [issue](https://github.com/HowenXu/nsg/issues)😋😋
- ~~单反在休眠后会迟迟扫不到BLE广播~~，相机在休眠后会立即静默，隔一段时间后才会间隔的广播。

## Release 构建（CI）

Release APK 由 GitHub Actions 自动构建并发布。

**流程**

- 推送形如 `v*` 的 tag 会触发 `.github/workflows/release.yml`。
- 工作流从仓库 secrets 还原 release keystore（密钥本身不进 git），再运行 `./gradlew assembleRelease`：仅当 `NSG_SIGN_RELEASE=true` 时（由 release 工作流的 job env 设置，其他 CI 任务及无 secrets 的 fork PR 仍构建为未签名包）通过 `KEYSTORE_PATH` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD` 环境变量经 `signingConfigs.release` 完成签名。
- Gradle 直接以 `NSG-v<版本号>-release.apk` 命名 release APK，工作流用 `apksigner verify` 与 `zipalign -c` 校验后附加到该 tag 的 GitHub Release。

本地 `assembleRelease` 构建恒为未签名，这是有意为之：无需任何 keystore 配置，任何干净 checkout 都能直接构建。所有 APK 统一命名为 `NSG-v<版本号>-<构建类型>.apk`（如 `NSG-v1.2.2-release.apk`、`NSG-v1.2.2-debug.apk`），因此本地 release 包虽带 `-release` 后缀，内容仍是未签名包，签名后才能安装。未签名 APK 不能直接安装（`adb install` 会拒绝）；要在本地冒烟测试 release 构建，请自行签名：

**方案 A — 用自己的 keystore 给未签名 APK 签名**

```bash
cd android
./gradlew assembleRelease
VERSION=$(grep -m1 -oP 'versionName = "\K[^"]+' app/build.gradle.kts)
APK="app/build/outputs/apk/release/NSG-v${VERSION}-release.apk"
zipalign -p -f 4 "$APK" app-aligned.apk
apksigner sign --ks /path/to/your.keystore --ks-pass pass:STOREPASS --ks-key-alias ALIAS --key-pass pass:KEYPASS --out nsg-local.apk app-aligned.apk
apksigner verify --print-certs nsg-local.apk
adb install nsg-local.apk
```

（`zipalign` / `apksigner` 位于 Android SDK build-tools 中，例如 `$ANDROID_HOME/build-tools/36.0.0/`。）

**方案 B — 用临时测试 key 复现 CI 签名路径**

```bash
keytool -genkeypair -keystore /tmp/test.keystore -alias test -keyalg RSA -keysize 2048 -validity 3650 \
  -storepass test123 -keypass test123 -dname "CN=test"
cd android
NSG_SIGN_RELEASE=true KEYSTORE_PATH=/tmp/test.keystore KEYSTORE_PASSWORD=test123 KEY_ALIAS=test KEY_PASSWORD=test123 \
  ./gradlew assembleRelease
# -> app/build/outputs/apk/release/NSG-v<版本号>-release.apk（已签名）
```

手动触发的工作流（`workflow_dispatch`）同样会构建、校验并签名，但产物以上传 workflow artifact 的形式提供，而不会发布 GitHub Release。

**所需的仓库 secrets**

在 **Settings -> Secrets and variables -> Actions** 中配置，缺一不可（缺失时工作流会在构建前直接失败，而不会发布坏包）：

| Secret | 含义 |
| --- | --- |
| `KEYSTORE_BASE64` | release `.keystore`/`.jks` 文件的 Base64 |
| `KEYSTORE_PASSWORD` | Keystore 密码 |
| `KEY_ALIAS` | Key 别名 |
| `KEY_PASSWORD` | Key 密码 |

**发版步骤**

1. 在 `app/build.gradle.kts` 中递增 `versionCode`/`versionName`。
2. 打 tag 并推送：`git tag v1.0.1 && git push origin v1.0.1`。
3. 从生成的 GitHub Release 下载签名好的 `NSG-v<版本号>-release.apk`。

