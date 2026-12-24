#!/system/bin/sh
# 卸载模块时的清理。
#
# bind 模式改的是挂载，不是分区文件：先把挂载摘掉，系统路径立刻回到厂商原 APK；
# /data/adb/pui_installer 里的 APK 副本也一并删掉（那是 bind 的源）。
# mount 模式的 APK 在模块目录里，会随模块一起被删；系统分区文件本身没动。
#
# 还要清掉 PMS 的解析缓存：缓存按 APK 路径命中，不清的话卸了模块重启，
# 系统仍会按「我们那份 APK」的解析结果来登记安装器。
MODDIR=${0%/*}
CONF="$MODDIR/install.conf"
STORE=/data/adb/pui_installer

if [ -f "$CONF" ]; then
    while IFS='|' read -r pkg apk target mode; do
        case "$pkg" in
            ''|'#'*) continue ;;
        esac
        # 懒卸载：安装器进程可能还开着 APK，普通 umount 会 EBUSY；
        # 摘掉挂载点后新打开的文件立刻回到厂商原 APK。
        umount -l "$target" 2>/dev/null
        cache_name=$(basename "$target")
        cache_base="${cache_name%.apk}"
        for cache_prefix in "$cache_name" "$cache_base" "$pkg"; do
            [ -n "$cache_prefix" ] || continue
            rm -f /data/system/package_cache/*/"$cache_prefix"-* 2>/dev/null
        done
    done < "$CONF"
fi

rm -rf "$STORE" 2>/dev/null
