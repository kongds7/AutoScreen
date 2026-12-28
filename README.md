# AutoScreen

Android 定时自动化工具：按计划点亮并解锁屏幕 → 回到桌面等待网络就绪 → 启动指定 App → 停留 N 秒 → 结束该应用 → 锁屏。
为「飞书自动打卡」这类必须在固定时间打开 App、又不能把屏幕一直亮着的场景而写，同时也能当作通用的定时开关应用工具。

- 包名：`com.kds.autoscreen`
- 当前版本：**v1.8**（versionCode 9）
- 安装包：`dist/AutoScreen-v1.8-debug.apk`
- 运行环境：小米 10（umi），HyperOS 1.0 / Android 13，**必须无锁屏密码**

---

## 1. 功能

| 能力 | 说明 |
|---|---|
| 定时任务 | 每天固定时刻触发，可加 ±N 分钟随机抖动；改时间/开关后自动重排 |
| 四种动作 | `0` 仅解锁 · `1` 解锁并启动 App · `2` 仅锁屏 · `3` 解锁→启动→等待→回桌面→结束应用→锁屏 |
| 网络等待 | 解锁后先回桌面停留 5 秒等 Wi-Fi 重连，校验 `INTERNET + VALIDATED`，最多再等 15 秒 |
| 定位检查 | 打卡依赖定位；系统定位关闭时自动打开（`WRITE_SECURE_SETTINGS`） |
| 定位预热 | 启动目标 App 前主动取一次定位填缓存（3 分钟内缓存则跳过，最多等 8 秒），避免目标 App 冷定位超时 |
| 结束应用 | 通过无障碍服务自动点击「应用信息 → 结束运行 → 确定」，真正 force-stop 目标进程 |
| 机内日志 | `files/run.log`（上限 800 行 / 128 KB），主界面「运行记录」可查看、清空 |
| 权限自检 | 主界面 7 项检查横幅 + 定位权限缺失时的红色提示条 |

### 一次触发的完整流程（action = 3）

```
系统闹钟 (AlarmManager, PendingIntent.getActivity)
  └─ UnlockActivity.onCreate / onNewIntent → startFlow()
       ├─ 持唤醒锁 + 挂 1×1 KEEP_SCREEN_ON 悬浮窗（钉屏，防锁屏层 10s 超时熄屏）
       ├─ ensureUnlocked()：requestDismissKeyguard，最多 5 次 × 600ms
       ├─ ensureLocationOn()：定位关闭则 Settings.Secure.putInt(LOCATION_MODE, 3)
       ├─ beginLocationWarmUp()：挂 NETWORK + GPS 请求一次 fix
       ├─ 回桌面，停留 5s（预热在后台跑）
       ├─ 校验网络 + 定位就绪，未就绪则每 1s 重试至 15s
       ├─ waitWarmThenLaunch()：拿到 fix 即启动，否则最多等 8s
       ├─ 启动目标 App，等待 delay 秒（默认 25）
       ├─ 无障碍结束目标应用（12s 截止时间制重试）
       ├─ 回桌面 → lockNow() 锁屏
       └─ 释放唤醒锁与常亮窗
```

---

## 2. 开发环境（精确版本）

本项目**没有任何第三方依赖**（纯 Android Framework API，`android.useAndroidX=false`），也**没有提交 Gradle Wrapper**，需要自备下列工具链。括号内是实际验证通过的版本。

| 组件 | 版本 | 说明 |
|---|---|---|
| JDK | **Eclipse Temurin 17.0.20.1**（x86_64） | 设 `JAVA_HOME`；源码级别 `JavaVersion.VERSION_17` |
| Gradle | **8.7** | 直接调用 `gradle-8.7/bin/gradle.bat`，无 `gradlew` |
| Android Gradle Plugin | **8.4.2** | 根 `build.gradle` 的 `plugins` 块 |
| Android SDK Platform | **android-34**（API 34，rev 3） | `compileSdk 34` / `targetSdk 34` |
| Android SDK Build-Tools | **34.0.0** | aapt2 / d8 / zipalign |
| Android SDK Platform-Tools | **37.0.1**（adb 1.0.41） | 安装、授权、取日志 |
| minSdk | **27**（Android 8.1） | |
| 编译依赖缓存 | `gradle-home/`（约 314 MB，不入库） | `GRADLE_USER_HOME` 指向它即可完全离线构建 |

> 本机布局（仅供参考，可自行调整）：
> `%LOCALAPPDATA%\Android\{jdk17, gradle-8.7, Sdk}`，离线缓存放在工作区 `android-build\gradle-home`。
> `cmdline-tools`（sdkmanager）与 `android-cli` **不是构建必需**，可以不放。

### 获取方式

- JDK 17：<https://adoptium.net/temurin/releases/?version=17>（选 x64 zip，解压即用）
- Gradle 8.7：<https://services.gradle.org/distributions/gradle-8.7-bin.zip>
- Android SDK：装 Android Studio 后在 SDK Manager 里勾选 *Android SDK Platform 34*、*Android SDK Build-Tools 34.0.0*、*Android SDK Platform-Tools*；或解压 cmdline-tools 后用 `sdkmanager` 安装同名组件。

---

## 3. 构建

`local.properties` 不入库，首次克隆后需自建（只一行）：

```properties
sdk.dir=C:/Users/<你>/AppData/Local/Android/Sdk
```

Windows PowerShell 构建（离线）：

```powershell
$env:JAVA_HOME       = "$env:LOCALAPPDATA\Android\jdk17"
$env:ANDROID_HOME    = "$env:LOCALAPPDATA\Android\Sdk"
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:GRADLE_USER_HOME = "<工作区>\android-build\gradle-home"   # 指向离线依赖缓存

& "$env:LOCALAPPDATA\Android\gradle-8.7\bin\gradle.bat" `
    -p "<工作区>\android-build\AutoScreen" assembleDebug --offline -q
```

- 产物：`app/build/outputs/apk/debug/app-debug.apk`
- 首次没有离线缓存时去掉 `--offline`，由 `settings.gradle` 里配置的阿里云镜像 + google() + mavenCentral() 拉取 AGP 8.4.2 及其传递依赖。
- 发布到仓库：把产物复制为 `dist/AutoScreen-v<版本>-debug.apk`，并同步 `app/build.gradle` 的 `versionCode` / `versionName`。

---

## 4. 安装与授权

```bash
adb install -r dist/AutoScreen-v1.8-debug.apk

# 签名级权限（debug 包可用 adb 授予）
adb shell pm grant com.kds.autoscreen android.permission.WRITE_SECURE_SETTINGS

# 危险权限：定位（v1.7 定位预热必需）
adb shell pm grant com.kds.autoscreen android.permission.ACCESS_FINE_LOCATION
adb shell pm grant com.kds.autoscreen android.permission.ACCESS_COARSE_LOCATION
adb shell appops set --uid com.kds.autoscreen android:fine_location allow
adb shell appops set --uid com.kds.autoscreen android:coarse_location allow
```

其余在系统设置里手工开启（主界面横幅会逐项引导）：设备管理员、悬浮窗、通知、电池优化白名单、精确闹钟、无障碍服务「定时解锁 · 结束应用」。

### ⚠ 三个必须记住的坑

1. **`adb install -r` 会清掉运行时定位权限**（`WRITE_SECURE_SETTINGS` 不受影响）。装完必须补 `pm grant`。
2. **`install -r` 后紧跟在同一批 shell 里执行 `pm grant` 可能不生效**，要单独再执行一次并复查 `dumpsys package ... | grep ACCESS_FINE_LOCATION` 为 `granted=true`。
3. **卸载重装会丢 `WRITE_SECURE_SETTINGS`**，需要重新 `pm grant`；同时会清空任务配置。

---

## 5. 配置

`config/tasks.default.json` 是一份干净的初始化配置（5 条任务，运行时字段已清零），字段与 `Task.toJson()` 一一对应，可直接作为「恢复默认任务 / 首次启动初始化」的数据源。

| 字段 | 类型 | 说明 |
|---|---|---|
| `id` | string | 任务唯一标识（10 位十六进制），用于 PendingIntent requestCode 与去重 |
| `hour` / `minute` | int | 基准时刻 |
| `action` | int | `0` 仅解锁 · `1` 解锁并启动 · `2` 仅锁屏 · `3` 解锁→启动→等待→回桌面→结束应用→锁屏 |
| `enabled` | bool | 是否启用 |
| `pkg` / `label` | string | 目标应用包名 / 显示名 |
| `delay` | int | 启动后停留秒数（默认 25） |
| `jitter` | int | 随机抖动 ± 分钟（0~60），每天重抽一次 |
| `killAfter` | bool | 结束后是否 force-stop 目标应用 |
| `lastBase` / `armedBase` / `armedAt` | long | **运行时字段**：已消费的基准时刻、已挂闹钟的基准与实际触发时刻；初始化时置 0 |

`config/autoscreen-20261118a.xml` 是原始 SharedPreferences 快照（`shared_prefs/autoscreen.xml`），可 `adb push` 直接还原，但含旧时间戳。

---

## 6. 调试与排错

**查看机内日志**（注意保持 UTF-8，PowerShell 直接重定向会乱码）：

```powershell
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$txt = & $adb -s <serial> exec-out run-as com.kds.autoscreen cat files/run.log
[System.IO.File]::WriteAllText("$PWD\run.log", ($txt -join "`r`n"), (New-Object System.Text.UTF8Encoding($false)))
```

**手动触发一次流程**：`UnlockActivity` 是 `exported=false`，`adb shell am start` 会被 `SecurityException` 拒绝。自测须临时改 Manifest 为 `exported="true"` 重装，再：

```bash
adb shell am start -n com.kds.autoscreen/.UnlockActivity \
  --es task_id test --ei action 3 --ei delay 25 --ez kill_after true --es target com.ss.android.lark
```

测完务必改回 `false` 重新安装，并重新补授定位权限。

**无线 adb**：本机 adb 守护进程会随命令结束被回收，需在单次调用内完成 `connect` 与后续命令，例如 `adb connect <ip>:<port>; sleep 1; adb -s <ip>:<port> shell '...'`。

**已知系统行为**：MIUI 锁屏层 `NotificationShade` 窗口的 `userActivityTimeout=10000`，亮屏后约 10 秒会强制熄屏并清空无障碍窗口树，因此流程全程用 `FLAG_KEEP_SCREEN_ON` 的 1×1 悬浮窗钉屏，而不是只靠 `WakeLock`。

---

## 7. 目录结构

```
AutoScreen/
├─ app/
│  ├─ build.gradle                       # AGP 8.4.2, compileSdk 34, 无第三方依赖
│  └─ src/main/
│     ├─ AndroidManifest.xml
│     ├─ java/com/kds/autoscreen/
│     │  ├─ MainActivity.java            # 任务列表、编辑、权限自检横幅、测试入口
│     │  ├─ UnlockActivity.java          # 核心流程：解锁→等网→预热→启动→结束→锁屏
│     │  ├─ AlarmReceiver.java           # 闹钟回调，分发 unlock/lock/kill/goHome
│     │  ├─ Scheduler.java               # AlarmManager 排程、抖动、重排
│     │  ├─ Task.java / Store.java       # 任务模型与 SharedPreferences 持久化
│     │  ├─ BootReceiver.java            # 开机 / 覆盖安装后重排全部闹钟
│     │  ├─ LockAdminReceiver.java       # 设备管理员（DevicePolicyManager.lockNow）
│     │  ├─ KillAccessibilityService.java# 无障碍点击「结束运行 → 确定」
│     │  ├─ OverlayHolder.java           # 常驻 1×1 悬浮窗与钉屏
│     │  ├─ RunLog.java                  # files/run.log 读写（800 行 / 128 KB 滚动）
│     │  └─ LogActivity.java             # 「运行记录」页面
│     └─ res/                            # 图标、主题、无障碍与设备管理员配置
├─ config/                               # 初始化配置与 prefs 快照
├─ dist/                                 # 已构建的 APK
├─ build.gradle / settings.gradle / gradle.properties
└─ .gitignore
```

---

## 8. 版本记录

| 版本 | 主要改动 |
|---|---|
| v1.2 | 无条件持唤醒锁 + 截止时间制重试，修「锁屏层 10 秒熄屏导致点不到结束运行」 |
| v1.3 | 解锁后回桌面停 5 秒等 Wi-Fi 重连，校验 `INTERNET + VALIDATED` |
| v1.4 | 检查并自动打开系统定位；移除读屏判断打卡结果（不可靠） |
| v1.5 | 机内运行日志 `files/run.log` 与「运行记录」页面 |
| v1.6 | `onNewIntent` 统一入口 + `ensureUnlocked()`；改用 `FLAG_KEEP_SCREEN_ON` 悬浮窗钉屏 |
| v1.7 | 定位预热：启动前主动取 fix（3 分钟缓存跳过，最多等 8 秒） |
| v1.8 | 主界面定位权限缺失红色提示条；权限自检从 6 项扩到 7 项 |
