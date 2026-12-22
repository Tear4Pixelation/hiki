#!/usr/bin/env bash
# Installs the Hiki desktop app for the current user as a normal program (Linux):
#   - builds `:app:createDistributable` (a self-contained app image with its own Java runtime; a JetBrains Runtime
#     with the Wayland toolkit when one is found, so the app runs natively on Wayland: see README.md, Build and run),
#   - installs it to ~/.local/opt/hiki-desktop (the previous install is replaced in one swap),
#   - writes the launcher entry ~/.local/share/applications/io.hiki.Hiki.desktop; the app's output goes to
#     ~/.local/state/hiki/desktop.log (about the last 5 MB).
# Run it again after each merge to update. The app's data in ~/.local/share/hiki is never touched.
#
# Another computer (x86_64 Linux, nothing else needed: the archive brings its own Java runtime):
#   here:  hiki/app/scripts/install-desktop.sh --package    → app/build/hiki-desktop-<version>-linux-x64.tar.gz
#   there: tar xzf hiki-desktop-*.tar.gz && hiki-desktop-*/install-desktop.sh --from hiki-desktop-*/Hiki
#
# Usage: hiki/app/scripts/install-desktop.sh [--uninstall] [--skip-build] [--package] [--from DIR]
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
project_dir="$(cd "$script_dir/../.." && pwd)"   # hiki/
data_home="${XDG_DATA_HOME:-$HOME/.local/share}"
install_dir="$HOME/.local/opt/hiki-desktop"
applications_dir="$data_home/applications"
desktop_file="$applications_dir/io.hiki.Hiki.desktop"
distributable_dir="$project_dir/app/build/compose/binaries/main/app/Hiki"
# AWT on X11/XWayland names the window class after the main class (dots become dashes); the dock groups by it.
window_class="io-hiki-app-MainKt"

refresh_desktop_database() {
    if command -v update-desktop-database >/dev/null 2>&1; then
        update-desktop-database "$applications_dir" || true
    fi
}

uninstall() {
    rm -f "$desktop_file"
    rm -rf "$install_dir" "$install_dir".new.* "$install_dir".old.*
    refresh_desktop_database
    echo "Hiki uninstalled (your data in $data_home/hiki was kept)."
}

skip_build=false
package_only=false
while (($#)); do
    case "$1" in
        --uninstall) uninstall; exit 0 ;;
        --skip-build) skip_build=true ;;
        --package) package_only=true ;;
        # An unpacked app image (from --package on another computer): install it, build nothing.
        --from) distributable_dir="$(cd "${2:?--from needs a directory}" && pwd)"; skip_build=true; shift ;;
        -h|--help) sed -n '2,13p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) echo "Unknown option: $1" >&2; exit 2 ;;
    esac
    shift
done

if [[ "$skip_build" == false ]]; then
    echo "Building the desktop app (:app:createDistributable)..."
    (cd "$project_dir" && ./gradlew --no-daemon --max-workers=2 :app:createDistributable)
fi
if [[ ! -x "$distributable_dir/bin/Hiki" ]]; then
    echo "No distributable at $distributable_dir (build failed?)" >&2
    exit 1
fi

if [[ "$package_only" == true ]]; then
    # The commit it was built from, e.g. v0.8.2-5-gbde0901 (the latest release tag, commits since, the commit).
    version="$(git -C "$project_dir" describe --tags --always 2>/dev/null || echo dev)"
    package_name="hiki-desktop-${version#v}-linux-$(uname -m | sed 's/x86_64/x64/')"
    package_staging="$(mktemp -d)"
    trap 'rm -rf "$package_staging"' EXIT
    mkdir "$package_staging/$package_name"
    cp -a "$distributable_dir" "$package_staging/$package_name/Hiki"
    cp "$0" "$package_staging/$package_name/install-desktop.sh"
    archive="$project_dir/app/build/$package_name.tar.gz"
    tar -C "$package_staging" -czf "$archive" "$package_name"
    echo "Packaged: $archive ($(du -h "$archive" | cut -f1))"
    echo "On the other computer: tar xzf $package_name.tar.gz && $package_name/install-desktop.sh --from $package_name/Hiki"
    exit 0
fi

# Stage the new install next to the old one (same file system), then swap it in.
mkdir -p "$(dirname "$install_dir")"
staging_dir="$install_dir.new.$$"
rm -rf "$staging_dir"
cp -a "$distributable_dir" "$staging_dir"
# How this app was installed: its "Update Hiki" dialog shows these steps (docs/update-flow.md §4.4, DesktopAppUpdater.kt).
printf 'script\n' > "$staging_dir/install-kind"
trap 'rm -rf "$staging_dir"' EXIT

# The launcher entry starts this wrapper, not bin/Hiki: a desktop launch otherwise throws the app's stdout/stderr away,
# so background failures left no trace. It appends them to ~/.local/state/hiki/desktop.log and keeps about 5 MB: at
# start, a log past 2.5 MB becomes desktop.log.1 (replacing the older one). The X11 restart (WaylandWindow.kt) inherits
# the same output.
launcher_wrapper="$staging_dir/bin/hiki-desktop"
cat >"$launcher_wrapper" <<'EOF_WRAPPER'
#!/usr/bin/env bash
log_directory="${XDG_STATE_HOME:-$HOME/.local/state}/hiki"
log_file="$log_directory/desktop.log"
rotate_bytes=$((2560 * 1024))
if mkdir -p "$log_directory" 2>/dev/null; then
    if [[ -f "$log_file" ]] && (($(stat -c %s "$log_file" 2>/dev/null || echo 0) > rotate_bytes)); then
        mv -f "$log_file" "$log_file.1"
    fi
    echo "=== Hiki started $(date -Is) (pid $$) ===" >>"$log_file"
    exec >>"$log_file" 2>&1
fi
export _JAVA_AWT_WM_NONREPARENTING=1
exec "$(dirname "$(readlink -f "$0")")/Hiki" "$@"
EOF_WRAPPER
chmod 755 "$launcher_wrapper"

if [[ -d "$install_dir" ]]; then
    # One atomic exchange where coreutils supports it (mv --exchange, coreutils >= 9.5); two renames otherwise.
    if mv --exchange -T "$staging_dir" "$install_dir" 2>/dev/null; then
        rm -rf "$staging_dir"   # now holds the previous install
    else
        old_dir="$install_dir.old.$$"
        mv -T "$install_dir" "$old_dir"
        mv -T "$staging_dir" "$install_dir"
        rm -rf "$old_dir"
    fi
else
    mv -T "$staging_dir" "$install_dir"
fi
trap - EXIT

icon_path="$install_dir/lib/Hiki.png"
[[ -f "$icon_path" ]] || icon_path="$project_dir/app/icons/hiki.png"

mkdir -p "$applications_dir"
desktop_temp="$(mktemp "$applications_dir/.io.hiki.Hiki.desktop.XXXXXX")"
# bin/hiki-desktop (above) sets _JAVA_AWT_WM_NONREPARENTING: Java assumes a window manager that draws frames around
# windows; under one that doesn't (tiling Wayland compositors like niri or sway, through XWayland) the content then
# doesn't fill the window.
cat >"$desktop_temp" <<EOF
[Desktop Entry]
Type=Application
Version=1.5
Name=Hiki
GenericName=Notes and Databases
Comment=Pages, databases and sync for your workspaces
Exec="$install_dir/bin/hiki-desktop"
Icon=$icon_path
Terminal=false
Categories=Office;
StartupNotify=true
StartupWMClass=$window_class
EOF
chmod 644 "$desktop_temp"
mv -f "$desktop_temp" "$desktop_file"
refresh_desktop_database

echo "Hiki installed to $install_dir"
echo "Launcher entry: $desktop_file"
