# PUI Installer

我懒，所以README.md是大肥鱼写的。

用 **PUI 设计系统**重写的系统安装器，替换 ColorOS 17 / Android 17 上的系统安装器
（AOSP PackageInstaller 17.7.4 / ColorOS 的 GooglePackageInstaller）。

同一份代码出 **两个包名**，互不影响：

| 变体 | applicationId | 用途 |
|---|---|---|
| 默认（aosp） | `com.android.packageinstaller` | AOSP / 大多数 ROM 的系统安装器 |
| `-PpuiVariant=google` | `com.google.android.packageinstaller` | Pixel / ColorOS 等带「Google 安装器」的 ROM |

模块会按设备上实际存在的系统安装器挑：谁在就接管谁（两个都在就都接管）。
两个 APK 也可以同时装在一台机器上共存（包名不同，互不覆盖）。

界面全部是 Compose + PUI 组件（灰底白卡、非凡洋红、20dp 圆角、悬浮胶囊导航栏），
安装能力走 `PackageInstaller` 会话，系统安装器身份带来静默安装 / 静默卸载。

```
PUIInstaller/
├── composeApp/src/commonMain/kotlin/com/panl/pui/    ← PUI 库（从 PUIDemo 1.0.92 原样搬入）
├── composeApp/src/androidMain/
│   ├── kotlin/com/panl/installer/
│   │   ├── core/          APK 解析、签名识别、安装引擎、设置、通知
│   │   └── ui/            首页 / 安装页 / 卸载页 / 设置 / 签名检测 / 应用商店能力
│   └── res/               自适应图标（含 -night 深色渐变底）、主题
├── magisk/                KernelSU / APatch / Magisk 模块
│   ├── customize.sh       挑包名 → 放模块树 / 拷到 /data/adb/pui_installer → 写 install.conf
│   ├── post-fs-data.sh    开机早期把 APK bind 到 /my_product 这类挂不上的分区
│   ├── service.sh         组件自愈 + mount 模式的 /data/app 兜底
│   └── webroot/           KernelSU WebUI 状态页
└── tools/build.sh         两个变体：构建 → zipalign → AOSP testkey 签名
```

---

## 一、

设备上的系统安装器有两种来路，模块都支持：

| 包名 | 典型路径 | 签名 |
|---|---|---|
| `com.android.packageinstaller` | `/system_ext/priv-app/PackageInstaller/` | AOSP testkey（公开） |
| `com.google.android.packageinstaller` | ColorOS 17：`/my_product/non_overlay/priv-app/GooglePackageInstaller/` | OEM 自己重签的（ColorOS 上是 `197f667a…`） |

AOSP 那份用公开测试密钥签名（`CN=Android, O=Android`，SHA-256 `a40da80a…`），
我们的 APK 用同一把密钥，因此可以：

- 以「系统应用更新」的身份覆盖安装（`UPDATED_SYSTEM_APP`），保留 `PRIVILEGED` 标志；
- 继续持有 `INSTALL_PACKAGES` / `DELETE_PACKAGES`，实现**静默安装、静默卸载**；
- 通过 KernelSU 模块直接替换系统分区里的 APK。

ColorOS 的 Google 安装器是 OEM 重新签过的，testkey 对不上。这里的办法是
**模块覆盖（mount / bind）**：PMS 开机扫描系统分区时，已经存在的包会沿用
`packages.xml` 里记的签名、不会拿新 APK 的证书去校验，所以照样能跑、照样保留
`PRIVILEGED` 与安装权限；但 `adb install -r` / `pm install` 这种“更新”路径会因签名
不一致被拒，模块里也刻意不对这种包做 `/data/app` 兜底。

> 换 ROM / 换签名后需要重新确认：`apksigner verify --print-certs` 对比系统 APK 的证书。
> 签名一致时可以 `adb install -r`；不一致时只能模块覆盖（本模块会自动处理）。

> **普通应用模式（没有 `INSTALL_PACKAGES`）**：`PackageInstallerService` 会校验会话上登记的
> `installerPackageName` 必须属于调用方 UID，所以 PUI 此时不会写入来源预设里的第三方包名
> （如 `com.android.vending` / `com.android.shell`），而是留空走普通会话，commit 后由系统弹出
> 确认界面。来源预设仍用于来源拦截；「安装途径」的伪造记录只对持有 `INSTALL_PACKAGES` 的
> 系统安装器生效。

> **应用内更新分享的安装包**：优先使用分享方通过 Intent 授予的临时读权限。只有文件名是
> 安装包 / 压缩包且 Provider 类名或 authority 含 `fileprovider`（大小写不敏感，兼容
> 王者荣耀 `ApolloFileprovider` 这类自定义 Provider 类名）时，缺少临时授权才会在已授权
> ROOT 下用 `content read` 读取原 URI 并暂存；失败时保留「重新选择文件」入口，且 `OPEN`
> 日志会记录 Intent flags、`FLAG_GRANT_READ_URI_PERMISSION` 与 `checkUriPermission` 结果。

---

## 二

### 1. 桌面图标 + 功能面板

- 自适应图标：`res/mipmap-anydpi-v26/ic_launcher.xml`
  - 图形：官方 `Directbox_Receive.svg` 原样搬入（24×24 视图，group 放大 3.2 倍居中），
    四个 path 全部改成白色；托盘与槽口保留原图 40% 的透明度，叠出来仍有层次
  - 亮色底：洋红斜向渐变（`drawable/ic_launcher_background.xml`）
  - **暗色底：深色渐变 + 左上柔光**（`drawable-night/ic_launcher_background.xml`），
    前景同样是白色，深底上对比度反而更强，因此不再单独做夜间前景
  - 单色层：Android 13+ 主题图标（只保留箭头 + 盒身剪影）
- 首页（`ui/main/HomeScreen.kt`）：Hero 状态卡 + 两个快捷入口 + 功能清单。
  新增功能只要往 `features` 列表里加一条，样式与点击行为统一。

### 2. 版本号对比（当前 → 更新后）

`ui/components/Widgets.kt` 的 `VersionCompareCard`：

```
当前 1.0.91 (92)   →   新版本 1.0.92 (93)
从 1.0.91 更新到 1.0.92，版本号 92 → 93
```

- 数据来自 `ApkInspector`：`getPackageArchiveInfo` 读 APK 的 versionName/versionCode，
  再与 `getPackageInfo` 的已安装版本比对，得到 `NEW / UPDATE / DOWNGRADE / REINSTALL` 四种关系；
- 未安装时左侧显示「未安装」，降级时整卡转错误色并提示去设置里开「允许降级安装」；
- 已安装应用列表（应用页）也逐行显示版本号。

### 3. 安装后删除安装包

- 设置 → 安装 → **安装后删除安装包**（另有「删除前确认」二级开关）；
- 安装成功后：先删暂存副本，再按开关删源文件；源是 `content://` 时依次尝试
  `ContentResolver.delete` → `DocumentsContract.deleteDocument` → 真实路径删除；
  这两个删除接口返回成功后会再确认源是否真的消失，避免不实现删除的 provider 造成假成功；
- 标准安装包后缀（`.apk` / `.apk.1` / `.apks` / `.xapk` / `.apkm`）直接允许删除。
  QQ 音乐等应用内更新会用 `.res` 等非标准后缀分享 APK；这类后缀**不加入全局白名单**，
  而是以本次安装源 APK 的 SHA-256 为凭据：只有 fd / 真实路径 / ROOT / 按名查找命中的
  文件哈希与源 APK 一致，且确有删除权限时才删除，避免放行普通 `.res` 资源文件；
- 结果页会明确显示「已删除安装包」；失败时区分「安装包未能删除（没有写入权限）」与
  「安装包未能删除（文件类型不受支持或无法验证）」，
  设置关掉时结果页也提供手动「删除安装包」按钮；
- 已声明 `MANAGE_EXTERNAL_STORAGE`，设置页有「文件访问权限」入口，
  用于处理 `file://` 形式的安装包（公共目录直读直删）。

### 4. AOSP 签名检测 + `SHOW_APP_INFO`

**签名检测**（`core/ApkSignature.kt`）：

- 读取 APK 的 v2/v3 签名块，解析 X.509 证书，输出主题、颁发者、SHA-256/SHA-1、算法、有效期；
- 内置 AOSP 四把公开密钥的证书指纹，命中即标记：

  | 密钥 | SHA-256 |
  |---|---|
  | testkey | `a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc` |
  | platform | `c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8` |
  | shared | `28bbfe4a7b97e74681dc55c2fbb6ccb8d6c74963733f6a46ae74d8c3a6e879fd` |
  | media | `465983f7791f2abeb43ea2cbdc7f21a8260b72bc08a55c839fc1a43bc741a81e` |

- 另外识别 Android 调试密钥（`CN=Android Debug`）；
- 安装页给出红色警告卡，独立的「签名检测」页列出全部签名者详情。

**`SHOW_APP_INFO`**（`ui/UninstallActivity.kt`）：

```xml
<intent-filter>
    <action android:name="android.intent.action.SHOW_APP_INFO" />
    <data android:scheme="package" />
</intent-filter>
```

LibChecker 里点应用图标 → 用本安装器打开 → 直接进「应用信息 + 卸载」页。
同一页面还接 `ACTION_DELETE` / `ACTION_UNINSTALL_PACKAGE` / `APPLICATION_DETAILS_SETTINGS`。

### 5. 注册应用商店（Registered App Store）

参考 <https://developer.android.com/registered-app-stores/overview>，
代码侧要求都落在清单与实现里：

- 声明 `android.permission.INSTALL_PACKAGES_AS_REGISTERED_APP_STORE`
  与 `android.permission.REQUEST_INSTALL_PACKAGES`；
- 处理安装 / 卸载 / 应用信息三类必需 Intent；
- 安装会话设置 `SessionParams.USER_ACTION_NOT_REQUIRED`（Android 16+ 的一键安装语义）；
- 安装页展示名称、开发者（签名者）、版本、大小、权限 —— RAS 对「清晰的应用信息」的要求；
- 「应用商店能力」页（`ui/AppStoreActivity.kt`）做 9 项自检 + 注册流程说明。

> 注册本身是 Google 的运营计划（企业资质、年费、MASA 认证、目录上报），代码无法替代；
> 页面只做代码侧自检与流程说明。

---

### 6. 外观：模糊与毛玻璃实时可调

设置 → 外观 / 导航栏，对应 PUI 令牌页那组控件（全部实时生效、落盘保存）：

| 控件 | 范围 | 作用 |
|---|---|---|
| 顶部模糊与毛玻璃 | 开关 | 整屏是否挂 AGSL 逐像素采样；关掉最省 GPU |
| 顶部模糊深度 | 2–100 px | 顶部渐进模糊的最强半径 |
| 卡片展开模糊 | 0–120 px | 对话框（PUI 卡片）弹出时，背后页面的模糊半径 |
| 导航栏 · 模糊半径 | 2–64 px | 悬浮胶囊的毛玻璃半径 |
| 导航栏 · 背景不透明度 | 0–100 % | 玻璃底色 alpha，0 为全透 |

实现上沿用 PUI 的两条路径：顶部 + 胶囊在**同一个 AGSL** 里算（`puiProgressiveTopBlur`），
对话框背后的模糊走 `puiRealtimeBlur`（RenderEffect，进度 0→1 动画）。

---

### 7. 实时活动（Live Updates）与 ColorOS 流体云

安装过程中会发一条**进度型实时活动**，被系统提升后在通知栏顶部常驻、并在状态栏显示胶囊。

| 项 | 做法 |
|---|---|
| 权限 | 清单声明 `POST_PROMOTED_NOTIFICATIONS`（普通权限，装包即授予） |
| 样式 | `Notification.ProgressStyle` + 两段进度（复制 30 / 安装 70），无进度时 `setProgressIndeterminate(true)` |
| 提升 | 请求 `requestPromotedOngoing`（见下方注意），并满足 ongoing / 有 contentTitle / 无自定义 RemoteViews / 渠道非 MIN |
| 胶囊文字 | `setShortCriticalText`：有进度给 `86%`，不确定时给「安装中」 |
| 渠道 | 专用 `install_live`（IMPORTANCE_DEFAULT）；结果通知仍走 `install_status`（LOW，发完即走） |
| 开关 | 设置 → 通知 → 安装进度实时活动 |

### 8. testOnly 测试包安装

`AndroidManifest.xml` 里 `android:testOnly="true"` 的包会被系统按 `INSTALL_FAILED_TEST_ONLY` 拒绝，
本安装器从三层放行：

- **会话标志**：写 `SessionParams` 时补 `INSTALL_ALLOW_TEST`（安全模式也只对真正的 testOnly 包补）；
- **签名权限**：清单声明 `android.permission.INSTALL_TEST_ONLY_PACKAGE`（Android 15+ 建会话时
  没有该权限会被 PMS 清掉 `INSTALL_ALLOW_TEST`）；替换系统安装器后沿用原安装器签名即可获得；
- **兜底**：结果收到 `INSTALL_FAILED_TEST_ONLY` 时用 ROOT 执行 `pm install -r -d -t`（分片把
  base 与 split 依次作为 `pm install` 的路径参数；设备端没有 `pm install-multiple` 命令）；
  外部会话转交安装的 `pm install` 路径也带 `-t`；
- **核心破解**：`corepatch` 新增 `TestOnlyHook`，在本安装器发起的安装请求上补
  `INSTALL_ALLOW_TEST`，核心破解页有「允许安装 testOnly 测试包」总开关可全局放行。

安装页会为 testOnly 包显示「testOnly 测试包」胶囊。

### 9. 页面转场（无缝动画与不支持机型的回退）

- **支持机型的无缝动画**：从首页 / 设置 / 应用列表的卡片进入子页时，`SeamlessNav`
  把卡片画成 Bitmap，通过厂商 SharedViewKit 的 `ActivityOptions` 做一镜到底；退出时用
  `overrideViewAnimationTransition` 原路返回。能力检查要求
  `ViewAnimationManager.isViewAnimationSupported() > 0`，且 ROM 通过 bootstrap
  ClassLoader 提供真正的 `com.androidex.animation.sharedview.ViewAnimationManager`。
  kit 自带的同名占位类调用时会抛 `UnsupportedOperationException`，不能拿默认
  ClassLoader 的 `Class.forName` 当作厂商实现存在的依据。
- **无 seamless 机型的回退**：普通 `startActivity` 不再用系统默认的整窗交叉淡化（两个
  页面会重叠约 0.4 秒出现重影）。基础主题 `Theme.PuiInstaller` 使用
  `Animation.PuiInstaller.Nav`：新页用 `pui_nav_open_enter` 从右侧滑入，旧页用
  `pui_nav_open_exit` 向左让出 20% 做视差；返回时用对应的 close 动画反向。原本使用
  `Theme.PuiInstaller.Transparent` 淡入淡出的全屏子页也继承这个回退转场。
- **不影响专用转场**：安装页 `Theme.PuiInstaller.Sheet`、`Auth` / `Invisible`、未读通知
  等使用的 `Dialog` 主题保持各自原来的动画（Sheet 底部滑入、Fade / 无动画）。
- **不影响支持机型的 seamless 分支**：有厂商实现时仍由 SharedViewKit 的
  `ActivityOptions` / `overrideViewAnimationTransition` 接管，主题的窗口转场只用于
  `supported == false` 的普通跳转。

---

## 三、构建与签名

```bash
# 需要 JDK 17+；SDK 路径写在 local.properties
./tools/build.sh

# 产物（一次出两个）：
#   out/PUIInstaller-<versionName>-<versionCode>.apk           com.android.packageinstaller
#   out/PUIInstaller-google-<versionName>-<versionCode>.apk    com.google.android.packageinstaller

# 只出某一个变体（CI / 调试用）：
./gradlew :composeApp:assembleRelease -PpuiVariant=google
```

脚本对每个变体做：`assembleRelease` → `zipalign -P 16 4` → `apksigner` 用
`testkey.pk8` + `testkey.x509.pem` 签名（v1+v2+v3），再逐个校验证书指纹 / v3 / 16 KB 对齐。
两个变体的 `applicationId` 不同，但代码、资源、签名完全一样。

密钥来自 AOSP `build/target/product/security/`，是公开的；不要用它签任何要分发的应用。
密钥目录默认 `/d/APK/keys`，可以用 `KEYS_DIR=/path/to/keys` 覆盖。

打模块：

```bash
python3 tools/build-module.py
# 产物：D:/APK/PUIInstaller-<versionName>-magisk.zip（没有 D: 时落到 out/ 下）
```

模块里同时带两份 APK（`files/PackageInstaller.apk` + `files/GooglePackageInstaller.apk`）。

---

## 四、部署到设备

**KernelSU / APatch / Magisk 模块（唯一方式）**

```bash
ksud module install out/PUIInstaller-3.8.73-magisk.zip
# 或者管理器里「从本地安装」选 zip
```

安装思路是 **mount 覆盖原安装器**，不走 `pm install`：

1. `customize.sh` 用 `pm path` 找 `com.android.packageinstaller` /
   `com.google.android.packageinstaller`，谁在系统分区就接管谁；
2. 标准分区 → 放进模块的 `system` 树，交给 magic mount / metamodule；
3. 没有 `/system` 软链的分区（ColorOS 的 `/my_product`）→ 拷到
   `/data/adb/pui_installer/`，`mount --bind` 到原路径；
4. 安装时立刻 `umount -l` + `mount --bind` 一次，并清掉 PMS 的解析缓存
   （`/data/system/package_cache/<APK 名>-*`）—— 不清的话软重启后 PMS 仍会拿
   旧解析结果，版本号会停厂商的 37、组件也还是原厂的；
5. 写 `install.conf`，`post-fs-data.sh` / `service.sh` / `action.sh` /
   `uninstall.sh` 都读它。

> **Android 15+ 特权权限白名单**：PUI 声明了
> `android.permission.START_ACTIVITIES_FROM_BACKGROUND`（ColorOS 的 ADB 请求在后台
> 到达时直接弹确认用）。它属于 `signature|privileged` 权限。Android 15+ 在
> `ro.control_privapp_permissions=enforce` 的 ROM 上会在
> `PackageManagerService.systemReady` 校验 privapp 白名单；原厂安装器的白名单里没有
> 这一项时，system_server 会抛出
> `IllegalStateException: Signature|privileged permissions not in privileged permission allowlist`
> 并不断崩溃重启，表现就是卡在开机第二屏/开机动画（Nothing OS 17 / A063 实测）。
>
> 3.8.90 起模块会按安装器所在分区把附加白名单
> `privapp-permissions-pui.xml` 放进 `system` / `system_ext` / `product` / `vendor`
> 的 `/etc/permissions`；Android 会将它和厂商白名单合并，不覆盖原有的
> `INSTALL_PACKAGES` / `DELETE_PACKAGES` 授权。`/my_product` 这类 bind 分区沿用 ROM
> 自带白名单（ColorOS 原厂安装器已有对应权限）。如果设备上的模块已经在系统里，
> 请更新到修复版后**清一次安装器的包解析缓存**再重启，见下面的卡开机急救。

临时 root / late-load 模式只需要 **软重启一次**（`ksud soft-reboot`）让 PMS
重新扫描，不用硬重启。之后每次开机 late-load 时 `post-fs-data.sh` 会重新挂载并
清缓存。

**ColorOS ADB 安装确认**

ColorOS 17 把 `adb install` 的确认请求通过厂商广播
`oplus.intent.action.OPLUS_INSTALL_FROM_ADB` 发给当前默认安装器，
而不是直接使用标准 `CONFIRM_INSTALL`。PUI 只接管这一条来源校验、暂存快照和
回执桥接，不维护另一套安装界面：

1. `ColorOsAdbReceiver` 校验厂商签名权限、发送 UID 和当前默认安装器身份，
   只接受 `INSTALL_FROM_ADB` 会话的 `vmdlNNNN.tmp/base.apk`；
2. 系统暂存的 base / split APK 会复制到 PUI 私有缓存并记录 SHA-256；进入正式
   流程前会再次核对文件列表和每个文件的哈希；
3. 校验通过后启动原版 `InstallActivity`，由原版 `InstallController` 和
   `LiveInstallService` 完成后续流程。ADB 安装包与文件管理器、分享或系统会话
   进入的安装包共用同一套确认状态机。

因此「浮窗」「全屏」「实时通知」「浮窗 + 通知」都沿用各自的原版路径：浮窗和全屏
走 `InstallController`，完成确认后也可以交给 `LiveInstallService`。用户自定义的
确认/结果界面、完成通知、打开应用、安装历史、触感、生物识别、实时通知自动安装、
安全模式重试、无签名补签、降级 root 兜底及 split 选择均使用对应原版入口已有的
实现。通过确认页返回、认证失败、黑名单/签名预检失败、安装失败或 Live 通知取消时，
PUI 会向 ColorOS 回传取消并清理私有快照；安装成功后只清理自己的快照，由系统安装
结果结束 ADB 会话。需要高权限才能发送的取消广播在 AOSP/testkey 变体中会通过已有
root 权限回传。

注意：较新的 adb 客户端可能自动采用 Incremental Install，这类安装不会经过
ColorOS 的安装器确认广播。需要确认界面时使用 `adb install --no-incremental`。
ColorOS 也可能跳过由 AOSP testkey 签名的测试目标；测试时请使用普通调试签名或
正式签名 APK。

ADB 输入是系统托管的暂存文件，不是用户选择的本地安装包。原版结果页只有在源文件
仍存在时才显示「删除安装包」，所以即使开启「安装后删除安装包」，ADB 安装也不会
出现删除提示、不会自动删除文件，并且不会改动 ColorOS 的 `vmdlNNNN.tmp` 暂存树。

模块目录形如（安装器就在模块文件夹里，不会“消失”在别的目录）：

```
/data/adb/modules/PUIAOSPPackageInstall/
├── files/GooglePackageInstaller.apk                  # bind 源（模块里留一份）
│   └── （AOSP 设备则是 files/PackageInstaller.apk）
├── privapp-permissions-pui.xml                        # 附加 privapp 白名单模板
├── system/system_ext/priv-app/PackageInstaller/…      # mount 模式才有的模块树
├── system/system_ext/etc/permissions/
│   └── privapp-permissions-pui.xml                    # 与安装器同分区的白名单
├── install.conf
├── post-fs-data.sh
├── service.sh
└── webroot/
```

`post-fs-data.sh` 的细节：挂载前先 `umount -l`（旧挂载的源文件被替换后 root 会是
`/deleted`，直接叠加 bind 会 ENOENT；懒卸载只摘挂载点，正在运行的安装器进程不受影响），
挂完再清一次解析缓存。

`service.sh` 在 `sys.boot_completed=1` 后清理安装器解析缓存。它不能用
`cmd package resolve-activity` 判断 PUI 是否生效：Pixel 停在锁屏、用户尚未首次解锁时，
`InstallActivity`（`directBootAware=false`）对该命令不可见，会误报 `PUI inactive`。
现在只检查包仍存在（`pm path`）且 `$MODDIR/files/<apk>` 与系统路径下的目标文件逐字节一致，
再清理缓存；锁屏状态也能在开机完成后完成清理。缓存前缀同时覆盖普通文件名和 Pixel Android
17 的 APK 目录布局（`GooglePackageInstaller.apk-*`）。

**两个包名共存**

两份 APK 包名不同，目标包名没被系统占用时可以直接再装一份（例如在 AOSP 安装器
的机器上装 `com.google.android.packageinstaller`），桌面会出现两个「PUI 安装器」，
设置 / 数据 / 签名检测互不影响。在模块里同时接管两个包名的设备上，两个都是
系统安装器身份。

**卸载 / 回滚**

管理器里卸载模块并重启：`uninstall.sh` 会 `umount -l` 摘掉挂载、清掉解析缓存、
删掉 `/data/adb/pui_installer`，系统分区里的原 APK 从头到尾没被改动，重启即恢复原样。

### 卡开机急救（保留数据）

如果刷的是未带白名单的 **3.8.89** 模块，或者模块已经禁用/进入 Magisk Safe mode 后
依然卡在开机动画，先看 adb 是否还能进（卡开机时常常仍可用）。PMS 的解析缓存
（如 `/data/system/package_cache/*/PackageInstaller-*`）仍保存 PUI 的版本号和权限声明，
即使实际 `/system/priv-app/PackageInstaller/PackageInstaller.apk` 已经回到原厂 APK，
system_server 下一次启动仍会按旧元数据校验白名单并继续崩。**不需要清数据**：

```sh
# 1) 旧模块先禁用（如果它已经处于 Safe mode/已有 disable 标记，这一步无害）
adb shell su -c 'touch /data/adb/modules/PUIAOSPPackageInstall/disable'

# 2) 只清安装器的 PMS 解析缓存
#    同时覆盖普通 APK、Pixel 17 的 APK 目录布局（.apk- 前缀）和真实包名前缀
adb shell su -c 'rm -f /data/system/package_cache/*/PackageInstaller-* /data/system/package_cache/*/PackageInstaller.apk-* /data/system/package_cache/*/GooglePackageInstaller-* /data/system/package_cache/*/GooglePackageInstaller.apk-* /data/system/package_cache/*/com.android.packageinstaller-* /data/system/package_cache/*/com.google.android.packageinstaller-*'

# 3) 等 zygote/system_server 自己重新启动；不放心就重启一次
adb reboot
```

Magisk 31+ 的 `su` 可能只在 `/debug_ramdisk/su`，`adb shell` 的 PATH 里没有；把上面的
`su -c` 换成 `/debug_ramdisk/su -c` 即可（A063 上急救就是这么做的）。KernelSU 通常
只有 `/system/bin/su`，或直接 `adb root`/root shell 执行。

Pixel 9 Pro XL（Android 17）的安装器是 APK 目录布局，实际缓存文件名是
`GooglePackageInstaller.apk-16--682105662`，所以只删 `GooglePackageInstaller-*`
是删不到的；这也是上面必须包含 `.apk-*` 两组的原因。

设备恢复后，刷入修复版模块，确认 `/system/etc/permissions/privapp-permissions-pui.xml`
存在，再重启。若 root `su` 不可用，用 recovery 文件管理器做第 1、2 步即可；**不要**
用 `rm -rf /data/system/package_cache` 或清 data，前者会连带删掉所有应用的解析缓存，
后者会丢数据，而且都没有必要。

> 正常卸载/修复版成功开机后，`service.sh` 会在 `sys.boot_completed=1` 后自动清掉安装器的
> 解析缓存，避免下一次禁用模块时还被旧元数据绊住。

> 不提供 `adb install -r` / `pm install` 的覆盖方式：ColorOS 的 Google 安装器是
> OEM 签名，和我们用的 testkey 不一致，pm 路径必被拒；mount 才是可行的那条路。

---
