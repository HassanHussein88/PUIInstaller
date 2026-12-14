#!/system/bin/sh
# 开机完成后的自愈（纯 mount 方案，不碰 pm install）。
#
# 1) 先把 APK 重新挂到系统安装器路径（post-fs-data.sh 幂等执行）。
#    late-load 模式有时只跑到 service 阶段，这里补一刀，保证挂载一定在。
# 2) 入口组件自愈：选择器能列出「安装器」，点下去却是
#      Unable to find explicit activity class {<pkg>/com.panl.installer.ui.InstallActivity}
#    原因是某些「接管安装 / 静默安装」的工具（爱玩机工具箱之类）或 LSPosed 模块把
#    组件禁用了。禁用状态按组件名记在 user state 里，卸载重装、重刷模块都不会清掉，
#    只能显式 enable。这里对 install.conf 里的每个包名都做一遍。
MODDIR=${0%/*}
STORE=/data/adb/pui_installer
CONF="$MODDIR/install.conf"
LOG="$STORE/service.log"

# 临时 root 整机重启后挂载会消失，卸载脚本却不会执行。
# 等本次扫描结束，只清理已确认由 PUI 接管的安装器解析缓存。
prepare_stock_rescan() {
    while IFS='|' read -r pkg apk target mode; do
        case "$pkg" in
            com.android.packageinstaller|com.google.android.packageinstaller) ;;
            *) continue ;;
        esac
        component="$pkg/com.panl.installer.ui.InstallActivity"
        if ! cmd package resolve-activity --brief --user 0 -n "$component" 2>/dev/null |
                grep -Fqx "$component"; then
            echo "$pkg: skip cache cleanup (PUI inactive)"
            continue
        fi
        if ! cmp -s "$MODDIR/files/$apk" "$target"; then
            echo "$pkg: skip cache cleanup (APK mismatch)"
            continue
        fi

        # PMS 扫描的是安装器目录，缓存前缀可能是目录名，也可能是真实包名：
        #   PackageInstaller-16-...
        #   com.google.android.packageinstaller-<token>-0-...
        parent=${target%/*}
        base=${parent##*/}
        case "$base" in
            OppoPackageInstaller|PackageInstaller|GooglePackageInstaller) ;;
            *) echo "$pkg: skip cache cleanup (unknown directory)"; continue ;;
        esac
        cleared=0
        for prefix in "$base" "$pkg"; do
            [ -n "$prefix" ] || continue
            for entry in /data/system/package_cache/*/"$prefix"-*; do
                [ -f "$entry" ] && [ ! -L "$entry" ] || continue
                if rm -f "$entry"; then
                    cleared=$((cleared + 1))
                else
                    echo "$pkg: failed to remove ${entry##*/}"
                fi
            done
        done
        echo "$pkg: stock rescan prepared ($cleared cache entries removed)"
    done < "$CONF"
}

(
    # late-load 模式下如果只跑到了 service 阶段，这里把挂载再补一遍（幂等）
    [ -f "$MODDIR/post-fs-data.sh" ] && sh "$MODDIR/post-fs-data.sh" --mount-only >/dev/null 2>&1

    i=0
    while [ "$i" -lt 90 ]; do
        if pm path android >/dev/null 2>&1; then
            break
        fi
        sleep 2
        i=$((i + 1))
    done

    [ -f "$CONF" ] || exit 0
    mkdir -p "$STORE" 2>/dev/null
    : > "$LOG" 2>/dev/null

    while IFS='|' read -r pkg apk target mode; do
        case "$pkg" in
            ''|'#'*) continue ;;
        esac

        pm path "$pkg" >/dev/null 2>&1 || continue

        pm enable --user 0 "$pkg/com.panl.installer.ui.InstallActivity" >/dev/null 2>&1
        pm enable --user 0 "$pkg/com.panl.installer.ui.UninstallActivity" >/dev/null 2>&1
        echo "$pkg: components checked ($mode)" >> "$LOG"
    done < "$CONF"

    i=0
    while [ "$(getprop sys.boot_completed)" != 1 ]; do
        if [ "$i" -ge 90 ]; then
            echo "skip cache cleanup (boot timeout)" >> "$LOG"
            exit 0
        fi
        sleep 2
        i=$((i + 1))
    done
    prepare_stock_rescan >> "$LOG" 2>&1
) &
