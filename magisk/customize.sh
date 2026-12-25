#!/system/bin/sh
# ─────────────────────────────────────────────────────────────────────────
# PUI 安装器 · 模块安装脚本
#
# 同一个 APK 有两个包名版本，谁在设备上就接管谁：
#   com.android.packageinstaller          AOSP / 大多数 ROM 的系统安装器
#   com.google.android.packageinstaller   Pixel / ColorOS 等带「Google 安装器」的 ROM
#   （ColorOS 17 那份 Google 安装器其实是从 AOSP 改包名来的，组件名还叫
#     com.android.packageinstaller.*，路径在 /my_product/non_overlay/priv-app 下）
#
# 接管方式 = **把 APK 挂到原安装器的位置**（不走 pm install，也不等 PMS 自己扫）：
#   1. 标准分区（/system、/system_ext、/product、/vendor…）：
#      APK 放进模块的 system 树，交给 magic mount / metamodule；
#   2. 模块树覆盖不到的分区（ColorOS 的 /my_product）：
#      把 APK 拷到 /data/adb/pui_installer/，开机 post-fs-data 时 mount --bind 到原路径。
#   两种方式都会在本次安装里**立刻 bind 一次**，并把 PMS 的解析缓存清掉，
#   这样临时 root / late-load 模式下只要软重启一次（ksud soft-reboot）就生效，
#   不需要硬重启。
#
# install.conf 里每行：
#   <包名>|<APK 文件名>|<系统 APK 绝对路径>|<mount|bind>
# post-fs-data.sh / service.sh / action.sh / uninstall.sh 都靠它工作。
# ─────────────────────────────────────────────────────────────────────────

PKG_AOSP="com.android.packageinstaller"
PKG_GOOGLE="com.google.android.packageinstaller"
STORE="/data/adb/pui_installer"
CONF="$MODPATH/install.conf"

found_any=0
# 1 = 检测到 NoMount 元模块：改用内核 VFS 重定向（nm rule add），不做任何挂载。
NOMOUNT=0

# APK 文件在模块 zip 里的名字（build-module.py 里对应写入）
apk_for() {
    case "$1" in
        "$PKG_GOOGLE") echo "GooglePackageInstaller.apk" ;;
        *)             echo "PackageInstaller.apk" ;;
    esac
}

# ---- 元模块检测：NoMount ----
# NoMount 用内核 VFS 重定向注入模块文件，不产生任何挂载（Play Integrity 看不到）。
# 两件事必须让路：
#   1. 不要 mount --bind —— 那是真实挂载，会出现在 /proc/mounts 里，正是 NoMount 要藏的；
#   2. 不要把整个 priv-app 目录塞进模块树 —— NoMount 2.4.0 上整目录注入会让 PMS
#      一个安装器都扫不到（`There must be exactly one installer; found []`，卡开机）。
# 所以装了 NoMount 就只做「单文件重定向」，和分区是不是 EROFS / dm-verity 无关：
# 分区一个字节都不写。
# NoMount 的 nm 不一定在 PATH 里（模块脚本的 PATH 只有 /system/bin 等），
# 这里把常见位置都试一遍，找到就用绝对路径调。
NM_BIN=""
find_nm() {
    [ -n "$NM_BIN" ] && [ -x "$NM_BIN" ] && return 0
    for c in "$(command -v nm 2>/dev/null)" \
             /data/adb/modules/*/system/bin/nm \
             /data/adb/modules/*/nm \
             /data/adb/ksu/bin/nm \
             /data/adb/ap/bin/nm; do
        if [ -n "$c" ] && [ -x "$c" ]; then
            NM_BIN="$c"
            return 0
        fi
    done
    return 1
}

detect_nomount() {
    if find_nm && "$NM_BIN" version >/dev/null 2>&1; then
        NOMOUNT=1
        ui_print "- NoMount detected ($NM_BIN): VFS redirect, no mounts"
    fi
}

# ---- 基础检查 ----
check_support() {
    android_ver=$(getprop ro.build.version.release)
    ui_print "- Android $android_ver"
    case "$android_ver" in
        ''|*[!0-9]*)
            ui_print "- ! Can't read Android version, keep going"
            return 0
            ;;
    esac
    # LineageOS 22.0 = Android 15；APK 自己 minSdk 34，从 15 起都能跑，
    # 所以门槛放到 15 —— LineageOS 23/24（Android 16/17）与 ColorOS 15~17 同样适用。
    [ "$android_ver" -ge 15 ] || abort "- Android $android_ver is not supported (need 15+)"
}

# ---- 找到系统分区里那份安装器 ----
# 有更新时 `pm path` 只给 /data/app/... 那条，所以先按 pm 查、查不到再扫常见目录
resolve_target() {
    rpkg="$1"
    sys_apk=""
    for p in $(pm path "$rpkg" 2>/dev/null | sed 's/^package://'); do
        case "$p" in
            /data/*) continue ;;
            *.apk) sys_apk=$p; break ;;
        esac
    done

    if [ -z "$sys_apk" ]; then
        case "$rpkg" in
            "$PKG_GOOGLE")
                dirs="/my_product/non_overlay/priv-app/GooglePackageInstaller
/my_product/priv-app/GooglePackageInstaller
/product/priv-app/GooglePackageInstaller
/system/product/priv-app/GooglePackageInstaller
/system_ext/priv-app/GooglePackageInstaller
/system/priv-app/GooglePackageInstaller
/odm/priv-app/GooglePackageInstaller"
                ;;
            *)
                dirs="/system_ext/priv-app/PackageInstaller
/system/priv-app/PackageInstaller
/system/system_ext/priv-app/PackageInstaller
/product/priv-app/PackageInstaller
/system/product/priv-app/PackageInstaller
/vendor/priv-app/PackageInstaller
/system_ext/priv-app/OppoPackageInstaller
/system/priv-app/OppoPackageInstaller"
                ;;
        esac
        for d in $dirs; do
            [ -d "$d" ] || continue
            # 旧版可能留下同名 .apk 目录，不能把 ls 输出的目录内容当作绝对路径。
            for f in "$d"/*.apk; do
                [ -f "$f" ] || continue
                sys_apk=$f
                break 2
            done
        done
    fi

    [ -n "$sys_apk" ] || return 1
    echo "$sys_apk"
}

# 绝对路径 → 模块内路径（统一用 system/ 前缀，/system 本身除外）。
# /system/system_ext、/system/product 在 Android 上都是指向真实分区的软链，
# 所以 system/system_ext/... 最终会落到 /system_ext/... 上。
to_rel() {
    case "$1" in
        /system/*) echo "${1#/}" ;;
        *)         echo "system$1" ;;
    esac
}

# 判断这个目标路径能不能靠模块树覆盖：/system 下有同名软链或目录就算能。
# 不能的话（例如 /my_product）退化成 bind。
resolve_mode() {
    mt_target="$1"
    mode=""
    rel=""
    case "$mt_target" in
        /system/*)
            mode="mount"
            rel="${mt_target#/}"
            ;;
        *)
            top="/$(echo "${mt_target#/}" | cut -d/ -f1)"
            if [ -e "/system$top" ] || [ -L "/system$top" ]; then
                mode="mount"
                rel="system$mt_target"
            else
                mode="bind"
            fi
            ;;
    esac
}

# PMS 会把系统 APK 的解析结果缓存在 /data/system/package_cache/<hash>/<前缀>-<flags>-<hash>。
# 前缀可能是 APK 文件名（PackageInstaller-...）、APK 目录布局的目录名
# （Pixel Android 17 的 Google 包实测是 GooglePackageInstaller.apk-16-...），
# 也可能是真实包名（com.google.android.packageinstaller-...），都要清。
# 这个缓存按「APK 路径」命中，不比较文件大小/时间 —— 覆盖了系统 APK 之后不清它，
# 软重启后 PMS 还是拿旧解析（实测：版本号仍显示厂商的 37，组件也还是原厂的）。
drop_parse_cache() {
    dpc_target="$1"
    dpc_pkg="$2"
    dpc_name=$(basename "$dpc_target")
    dpc_base="${dpc_name%.apk}"
    for dpc_prefix in "$dpc_name" "$dpc_base" "$dpc_pkg"; do
        [ -n "$dpc_prefix" ] || continue
        rm -f /data/system/package_cache/*/"$dpc_prefix"-* 2>/dev/null
    done
}

# 处理一个包名：找目标 → 放模块树 / 拷到 STORE → 写 install.conf
install_one() {
    ipkg="$1"
    apk=$(apk_for "$ipkg")
    src="$MODPATH/files/$apk"

    if [ ! -f "$src" ]; then
        ui_print "- ! $apk missing in module, skip $ipkg"
        return 0
    fi

    target=$(resolve_target "$ipkg") || target=""
    if [ -z "$target" ]; then
        ui_print "- $ipkg is not installed, skip"
        return 0
    fi

    target_dir=$(dirname "$target")
    target_name=$(basename "$target")

    # rel 只表示父目录；下面写入模块树时才拼接一次 APK 文件名。
    resolve_mode "$target_dir"

    # NoMount 在的时候只做单文件重定向，不进模块树（见 detect_nomount 的注释）
    if [ "$NOMOUNT" = "1" ]; then
        mode="nomount"
        ui_print "- $ipkg -> $target (NoMount VFS redirect)"
    fi

    if [ "$mode" = "mount" ]; then
        ui_print "- $ipkg -> /$rel/$target_name (module overlay)"
        mkdir -p "$MODPATH/$rel" || abort "- Can't create $MODPATH/$rel"
        # mv 遇到旧版残留的同名目录会把文件移到里面，不能继续安装。
        [ ! -d "$MODPATH/$rel/$target_name" ] || abort "- Stale APK directory: $rel/$target_name. Remove the old module and reinstall."
        # 先写临时名再 rename：模块更新时旧 APK 可能正被 system_server mmap，
        # 直接覆盖会 ETXTBSY（Text file busy）；rename 不会碰旧 inode。
        cp -f "$src" "$MODPATH/$rel/.$target_name.new" || abort "- Copy failed: $rel/$target_name"
        mv -f "$MODPATH/$rel/.$target_name.new" "$MODPATH/$rel/$target_name" || abort "- Move failed: $rel/$target_name"
        [ -f "$MODPATH/$rel/$target_name" ] && [ -s "$MODPATH/$rel/$target_name" ] || abort "- Invalid overlay APK: $rel/$target_name"
        chmod 755 "$MODPATH/$rel" 2>/dev/null
    else
        ui_print "- $ipkg -> $target (bind mount)"
    fi

    # 统一备份一份到 /data/adb：
    #   - bind 模式的挂载源；
    #   - mount 模式挂载失败时 post-fs-data.sh 的兜底源。
    mkdir -p "$STORE" || abort "- Can't create $STORE"
    cp -f "$src" "$STORE/.$apk.new" || abort "- Copy failed: $STORE/$apk"
    mv -f "$STORE/.$apk.new" "$STORE/$apk" || abort "- Move failed: $STORE/$apk"
    chmod 0644 "$STORE/$apk"
    # /data 下的文件默认是 adb_data_file 上下文，安装器进程读不到，必须改 system_file
    chcon u:object_r:system_file:s0 "$STORE/$apk" 2>/dev/null || true

    # 同一个包名如果在 /data/app 里还有一份「更新」（例如之前用 APK 装过 PUI），
    # PMS 会优先用 /data/app 那份，模块挂上去的这份等于白挂 —— 而且签名不一样还会
    # 直接判定为签名冲突。这里只提醒，不动用户的数据。
    for data_apk in $(pm path "$ipkg" 2>/dev/null | sed 's/^package://'); do
        case "$data_apk" in
            /data/app/*)
                ui_print "- ! $ipkg is also installed in /data/app ($data_apk)"
                ui_print "- ! Uninstall that copy first, or the module's system APK stays hidden"
                ;;
        esac
    done

    echo "$ipkg|$apk|$target|$mode" >> "$CONF"
    found_any=1
}

# PUI 声明了 START_ACTIVITIES_FROM_BACKGROUND（ColorOS 的 ADB 请求在后台到达时直接弹确认）。
# Android 15+ 在 ro.control_privapp_permissions=enforce 的 ROM 上会在开机时校验
# privapp 权限白名单。原厂 PackageInstaller 的白名单（如 AOSP 的
# privapp-permissions-platform.xml）没有这一项时，system_server 在
# PackageManagerService.systemReady 抛 IllegalStateException 并每 5 秒崩溃重启，
# 表现就是永远停在开机动画（Nothing OS 17 / A063 实测）。
#
# Android 会合并同一分区 /etc/permissions 下的多份白名单，所以这里在安装器的
# 同一分区放一份只包含该权限的附加文件；不覆盖厂商白名单文件，原有
# INSTALL_PACKAGES / DELETE_PACKAGES 等授权不受影响。
#
# 标准分区能走模块树；/my_product 这类没有 /system 软链的分区无法为白名单
# 新建一个 bind 挂载点，跳过并沿用该 ROM 自己的白名单。
privapp_rel_for_dir() {
    case "$1" in
        /system/etc/permissions)
            if [ -d /system/etc/permissions ]; then echo "system/etc/permissions"; fi ;;
        /system_ext/etc/permissions)
            if [ -d /system/system_ext/etc/permissions ]; then echo "system/system_ext/etc/permissions"; fi ;;
        /product/etc/permissions)
            if [ -d /system/product/etc/permissions ]; then echo "system/product/etc/permissions"; fi ;;
        /vendor/etc/permissions)
            if [ -d /system/vendor/etc/permissions ]; then echo "system/vendor/etc/permissions"; fi ;;
        /odm/etc/permissions)
            if [ -d /system/odm/etc/permissions ]; then echo "system/odm/etc/permissions"; fi ;;
    esac
}

install_privapp_allowlist() {
    ipa_template="$MODPATH/privapp-permissions-pui.xml"
    [ -f "$ipa_template" ] || abort "- Missing privapp allowlist template: $ipa_template"
    ipa_seen="|"
    while IFS='|' read -r ipa_pkg ipa_apk ipa_target ipa_mode; do
        case "$ipa_pkg" in
            ''|'#'*) continue ;;
        esac
        ipa_target_dir=$(dirname "$ipa_target")
        case "$ipa_target_dir" in
            /system/priv-app|/system/priv-app/*) ipa_perm_dir=/system/etc/permissions ;;
            /system_ext/*|/system/system_ext/*)   ipa_perm_dir=/system_ext/etc/permissions ;;
            /product/*|/system/product/*)         ipa_perm_dir=/product/etc/permissions ;;
            /vendor/*|/system/vendor/*)           ipa_perm_dir=/vendor/etc/permissions ;;
            /odm/*)                               ipa_perm_dir=/odm/etc/permissions ;;
            *) continue ;;
        esac
        [ -d "$ipa_perm_dir" ] || continue
        case "$ipa_seen" in *"|$ipa_perm_dir|"*) continue ;; esac
        ipa_seen="$ipa_seen$ipa_perm_dir|"
        ipa_rel=$(privapp_rel_for_dir "$ipa_perm_dir")
        if [ -z "$ipa_rel" ]; then
            # /my_product 这类分区没有 /system 软链，模块树和 bind 都放不进新文件。
            # NoMount 可以往只读目录里注入新文件，那就用它的规则把白名单塞进去。
            if [ "$NOMOUNT" = "1" ] && find_nm; then
                ipa_new="$ipa_perm_dir/privapp-permissions-pui.xml"
                if "$NM_BIN" rule add "$ipa_new" "$ipa_template" >/dev/null 2>&1; then
                    ui_print "- privapp allowlist -> $ipa_new (NoMount)"
                else
                    ui_print "- ! NoMount could not inject $ipa_new"
                fi
            else
                ui_print "- ! No same-partition privapp overlay for $ipa_perm_dir, skipped"
            fi
            continue
        fi
        mkdir -p "$MODPATH/$ipa_rel" || abort "- Can't create $MODPATH/$ipa_rel"
        cp -f "$ipa_template" "$MODPATH/$ipa_rel/privapp-permissions-pui.xml" ||
            abort "- Can't write privapp allowlist to $ipa_rel"
        chmod 644 "$MODPATH/$ipa_rel/privapp-permissions-pui.xml" 2>/dev/null
        ui_print "- privapp allowlist -> /$ipa_rel/privapp-permissions-pui.xml"
    done < "$CONF"
}

# 装完立刻把 APK bind 到原位置（临时 root / late-load 模式：不用等下一次开机）
apply_binds() {
    while IFS='|' read -r pkg apk target mode; do
        case "$pkg" in
            ''|'#'*) continue ;;
        esac

        SRC="$STORE/$apk"
        [ -f "$SRC" ] || continue
        [ -f "$target" ] || continue

        # 先懒卸载旧挂载：模块更新/重复安装时，旧挂载的源文件已经被新文件替换，
        # 它的 mount root 会变成 “/deleted”，直接在它上面再 bind 会 ENOENT。
        # umount -l 只把挂载点从命名空间里摘掉，正在运行的进程（比如安装器自己）
        # 已经持有的旧 inode 不受影响，随后的 bind 就能干净地接上。
        umount -l "$target" 2>/dev/null

        if [ "$mode" = "nomount" ]; then
            # NoMount 的重定向：只把这一个 APK 文件指过去，不产生挂载
            if find_nm && "$NM_BIN" rule add "$target" "$SRC" >/dev/null 2>&1; then
                ui_print "- Redirected (NoMount): $target"
            elif mount --bind "$SRC" "$target" 2>/dev/null; then
                # NoMount 在但 nm 失败（LKM 没加载）：退回 bind，至少能用
                ui_print "- ! nm rule failed, bind mount instead: $target"
            else
                ui_print "- ! Redirect and bind both failed: $target"
            fi
        elif mount --bind "$SRC" "$target" 2>/dev/null; then
            ui_print "- Mounted: $target"
        else
            ui_print "- ! Mount failed: $target"
        fi

        # 不管挂没挂上，都把旧解析缓存清掉；清完必须软重启才会重新扫描
        drop_parse_cache "$target" "$pkg"
    done < "$CONF"
}

# install.conf 里某个目录是不是当前接管的目标目录
is_target_dir() {
    itd_dir="$1"
    while IFS='|' read -r itd_pkg itd_apk itd_target itd_mode; do
        case "$itd_pkg" in
            ''|'#'*) continue ;;
        esac
        [ "$(dirname "$itd_target")" = "$itd_dir" ] && return 0
    done < "$CONF"
    return 1
}

# ColorOS 上同一个包名可能有两份（PackageInstaller / OppoPackageInstaller /
# GooglePackageInstaller），PMS 扫描时目录名靠前的先进，非目标那份会把我们的顶掉
# （3.7.41 实测踩过）。把非目标的那些目录盖成空目录 + REPLACE。
# 注意：只对模块树能覆盖的标准分区做得到；/my_product 这种靠 bind 的目录没法 REPLACE。
hide_duplicates() {
    # NoMount 下没有模块树可用，重复的安装器目录用 whiteout 规则藏掉
    if [ "$NOMOUNT" = "1" ]; then
        for base in /system_ext/priv-app /system/priv-app /product/priv-app \
                    /system/product/priv-app /vendor/priv-app /system/vendor/priv-app; do
            for name in PackageInstaller OppoPackageInstaller GooglePackageInstaller; do
                d="$base/$name"
                [ -d "$d" ] || continue
                is_target_dir "$d" && continue
                if find_nm && "$NM_BIN" rule add --whiteout "$d" >/dev/null 2>&1; then
                    ui_print "- Hidden duplicate installer (NoMount whiteout): $d"
                else
                    ui_print "- ! Can't hide duplicate installer: $d"
                fi
            done
        done
        return 0
    fi
    for base in /system_ext/priv-app /system/priv-app /product/priv-app \
                /system/product/priv-app /vendor/priv-app /system/vendor/priv-app; do
        for name in PackageInstaller OppoPackageInstaller GooglePackageInstaller; do
            d="$base/$name"
            [ -d "$d" ] || continue
            is_target_dir "$d" && continue
            hrel=$(to_rel "$d")
            mkdir -p "$MODPATH/$hrel" || continue
            REPLACE="$REPLACE /$hrel"
            ui_print "- Hiding duplicate installer: $d"
        done
    done
}

# 从应用里 su 调 apd / ksud / magisk 刷模块时，解出来的文件会继承调用方的 SELinux
# 类别（u:object_r:system_file:s0:c129,c257,c512,c768）。overlay 之后所有普通 app
# 进程 search 被拒，APK 变成「打不开」，安装器点开就闪退。
# 这里统一归位成不带类别的 system_file，不管用哪种方式刷入都是干净的。
fix_labels() {
    [ -d "$MODPATH/system" ] || return 0
    if command -v chcon >/dev/null 2>&1; then
        if chcon -R u:object_r:system_file:s0 "$MODPATH/system" 2>/dev/null; then
            ui_print "- SELinux labels fixed"
        else
            ui_print "- ! Relabel failed, run chcon manually if it won't boot"
        fi
    else
        ui_print "- ! chcon not found, skip relabel"
    fi
}

# 模块目录里只留本机用得上的那份 APK：files/ 不删，用户能在模块文件夹里
# 直接看到安装器（bind 源也在这里，/data 那份丢了还能自动恢复）。
prune_files() {
    for f in "$MODPATH/files"/*.apk; do
        [ -f "$f" ] || continue
        pf_name=$(basename "$f")
        pf_keep=0
        while IFS='|' read -r pf_pkg pf_apk pf_target pf_mode; do
            case "$pf_pkg" in
                ''|'#'*) continue ;;
            esac
            [ "$pf_apk" = "$pf_name" ] && pf_keep=1 && break
        done < "$CONF"
        [ "$pf_keep" = "1" ] || rm -f "$f"
    done
}

clean_files() {
    rm -rf "$MODPATH/addon" 2>/dev/null
    rm -f "$MODPATH/install.sh" 2>/dev/null
    prune_files
    # apply_binds 已按目标清理安装器解析缓存，保留其他应用的缓存。
}

run_install() {
    command -v mods_center >/dev/null 2>&1 && mods_center
    check_support
    detect_nomount
    mkdir -p "$STORE" || abort "- Can't create $STORE"
    : > "$CONF"

    install_one "$PKG_AOSP"
    install_one "$PKG_GOOGLE"

    if [ "$found_any" != "1" ]; then
        abort "- Can't locate a supported system PackageInstaller (com.android / com.google)"
    fi

    # 先写同分区的 privapp 白名单（否则 Android 15+ 强制校验的 ROM 会卡开机），
    # 再 bind + 清缓存，最后收拾文件；最后提示软重启
    install_privapp_allowlist
    apply_binds
    hide_duplicates
    fix_labels
    clean_files

    ver=$(grep '^version=' "$MODPATH/module.prop" | cut -d= -f2)
    ui_print "- PUI Installer $ver installed"
    ui_print "- 临时 root / late-load：请软重启一次（ksud soft-reboot）让系统重新扫描安装器"
}

run_install
