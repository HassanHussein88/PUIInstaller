#!/system/bin/sh
# 开机早期 / late-load 阶段：把 /data/adb/pui_installer 里的 APK
# mount --bind 到系统安装器的真实路径上。
#
# install.conf 由 customize.sh 生成，每行：
#     <包名>|<APK 文件名>|<系统 APK 绝对路径>|<mount|bind>
#
#   bind  —— 模块树覆盖不到的分区（ColorOS 的 /my_product），每次都要 bind；
#   mount —— 模块树本来就能覆盖，这里只在「没覆盖成功」时兜底
#            （目标文件大小和模块里的 APK 不一样，说明还是厂商原包）。
#
# 两个关键点：
#   1. APK 的 SELinux 标签必须是 system_file，否则普通 app 进程读不到；
#   2. 每次都要清掉 PMS 的解析缓存（/data/system/package_cache）。
#      这份缓存按 APK 路径命中、不比较文件大小/时间，覆盖系统 APK 后不清它，
#      软重启后 PMS 仍会拿旧解析结果（实测版本号停在厂商的 37），
#      表现就是「挂了等于没挂」。
MODDIR=${0%/*}
STORE=/data/adb/pui_installer
CONF="$MODDIR/install.conf"
LOG="$STORE/mount.log"

[ -f "$CONF" ] || exit 0
mkdir -p "$STORE" 2>/dev/null
: > "$LOG" 2>/dev/null

while IFS='|' read -r pkg apk target mode; do
    case "$pkg" in
        ''|'#'*) continue ;;
    esac

    SRC="$STORE/$apk"
    # /data 里的副本被清掉时，从模块目录补回来（模块文件夹里一直留着一份）
    if [ ! -f "$SRC" ] && [ -f "$MODDIR/files/$apk" ]; then
        cp -f "$MODDIR/files/$apk" "$STORE/.$apk.new" 2>/dev/null &&
            mv -f "$STORE/.$apk.new" "$SRC" 2>/dev/null
        chmod 0644 "$SRC" 2>/dev/null
        chcon u:object_r:system_file:s0 "$SRC" 2>/dev/null
    fi

    if [ ! -f "$SRC" ] || [ ! -f "$target" ]; then
        echo "$pkg: skip (src=$SRC target=$target)" >> "$LOG"
        continue
    fi

    a=$(stat -c %s "$SRC" 2>/dev/null)
    b=$(stat -c %s "$target" 2>/dev/null)

    # bind 模式每次都重挂：源文件可能已经换成新版本，旧的挂载要拆掉；
    # mount 模式只在模块树没盖住时兜底。
    if [ "$mode" = "nomount" ]; then
        # NoMount：单文件 VFS 重定向，不产生挂载（NoMount 的规则只在 RAM 里，重启后由这里补回）
        chcon u:object_r:system_file:s0 "$SRC" 2>/dev/null
        NM_BIN=""
        for c in "$(command -v nm 2>/dev/null)" /data/adb/modules/*/system/bin/nm /data/adb/modules/*/nm /data/adb/ksu/bin/nm /data/adb/ap/bin/nm; do
            if [ -n "$c" ] && [ -x "$c" ]; then NM_BIN="$c"; break; fi
        done
        if [ -n "$NM_BIN" ] && "$NM_BIN" rule add "$target" "$SRC" >/dev/null 2>&1; then
            echo "$pkg: nomount redirect ok -> $target" >> "$LOG"
        elif mount --bind "$SRC" "$target" 2>/dev/null; then
            echo "$pkg: nomount failed, bind ok -> $target" >> "$LOG"
        else
            echo "$pkg: nomount and bind FAILED -> $target" >> "$LOG"
        fi
    elif [ "$mode" = "bind" ] || { [ -n "$a" ] && [ "$a" != "$b" ]; }; then
        chcon u:object_r:system_file:s0 "$SRC" 2>/dev/null
        # 懒卸载：旧挂载的源文件被替换后 root 是 “/deleted”，
        # 直接叠加 bind 会 ENOENT；umount -l 只摘挂载点，不影响已打开它的进程。
        umount -l "$target" 2>/dev/null
        if mount --bind "$SRC" "$target" 2>/dev/null; then
            echo "$pkg: bind ok -> $target" >> "$LOG"
        else
            echo "$pkg: bind FAILED -> $target" >> "$LOG"
        fi
    else
        echo "$pkg: already in place" >> "$LOG"
    fi

    # service.sh 补挂时，等系统启动完成并确认 PUI 生效后再处理缓存。
    [ "$1" = "--mount-only" ] && continue
    # 关键：清掉旧解析缓存。清完要下一次软重启 / 开机扫描才会用新 APK。
    # 缓存前缀可能是 APK 文件名/APK 目录名（PackageInstaller-...、
    # Pixel Android 17 实测的 GooglePackageInstaller.apk-...），也可能是真实包名
    # （com.google.android.packageinstaller-...），都要清。
    cache_name=$(basename "$target")
    cache_base="${cache_name%.apk}"
    for cache_prefix in "$cache_name" "$cache_base" "$pkg"; do
        [ -n "$cache_prefix" ] || continue
        rm -f /data/system/package_cache/*/"$cache_prefix"-* 2>/dev/null
    done
done < "$CONF"
