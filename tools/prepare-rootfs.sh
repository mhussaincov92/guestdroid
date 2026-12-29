#!/system/bin/sh
# Adjusts an extracted Android 7.1 root filesystem for gdsup/proot. Idempotent.
# Usage: prepare-rootfs.sh ROOTFS
set -e
R=${1:?rootfs}
API=$(sed -n 's/^ro.build.version.sdk=//p' "$R/system/build.prop" 2>/dev/null)
API=${API:-25}
chmod -R u+rwX "$R/.gd" 2>/dev/null || true
# Volatile state (tmpfs on a real device).
chmod -R u+rwX "$R/dev" 2>/dev/null || true
rm -rf "$R/dev/__properties__" "$R/dev/socket" "$R/dev/.booting"
mkdir -p "$R/.gd/empty" "$R/dev/socket" "$R/dev/graphics" "$R/dev/input" "$R/data"
# Placeholders: gdsup replaces descriptors of these files on the first ioctl.
for f in dev/binder dev/hwbinder dev/vndbinder dev/graphics/fb0 dev/input/event0 dev/input/event1; do [ -e "$R/$f" ] || : > "$R/$f"; chmod 666 "$R/$f"; done
rm -f "$R/system/lib64/egl/libGLES.so"
# Android 8, 9 and 11: SurfaceFlinger needs OpenGL ES 2.0, which libGLES_android does not have.
# The loader takes a vendor software renderer named lib*_swiftshader.so; GuestDroid installs
# SwiftShader there (from .gd/swiftshader).
if [ "$API" -ge 26 ] && [ -f "$R/.gd/swiftshader/libEGL_swiftshader.so" ]; then
	E="$R/vendor/lib64/egl"
	if [ -d "$E.gd-hidden" ] && [ ! -d "$E" ]; then mv "$E.gd-hidden" "$E"; fi
	mkdir -p "$E"
	chmod 0755 "$E"
	rm -f "$E/libGLES_swiftshader.so"
	for f in "$R"/.gd/swiftshader/*_swiftshader.so; do if [ -f "$f" ]; then cp "$f" "$E/"; fi; done
	# Their libc++.so dependency is renamed to libgdc.so: a shim over the guest's libc++ (native/libgdc).
	if [ -f "$R/.gd/lib/libgdc.so" ]; then cp "$R/.gd/lib/libgdc.so" "$R/vendor/lib64/"; fi
	# Android 8: SwiftShader's libraries are outside the vendor (sphal) namespace's links; the
	# namespace configuration moves aside. Android 9's sphal namespace provides them (and its HALs
	# need the VNDK paths it sets up).
	for f in "$R"/system/etc/ld.config*.txt "$R"/system/etc/ld.config*.txt.gd-hidden; do
		[ -f "$f" ] || continue
		case "$f" in
		*.gd-hidden) if [ "$API" -ge 28 ]; then mv "$f" "${f%.gd-hidden}"; fi ;;
		*) if [ "$API" -le 27 ]; then mv "$f" "$f.gd-hidden"; fi ;;
		esac
	done
fi
# 64-bit-only images (no app_process32) that still ask for a 32-bit secondary zygote: init
# fails to start it and restarts the primary zygote with everything that depends on it.
if [ ! -e "$R/system/bin/app_process32" ]; then
	for f in "$R/vendor/default.prop" "$R/system/etc/prop.default" "$R/system/build.prop" "$R/vendor/build.prop"; do
		if [ -f "$f" ] && grep -q '^ro.zygote=zygote64_32$' "$f"; then
			sed -i 's/^ro.zygote=zygote64_32$/ro.zygote=zygote64/' "$f"
		fi
	done
	# The primary zygote's service, without the secondary one.
	for d in "$R" "$R/system/etc/init/hw"; do
		if [ -f "$d/init.zygote64_32.rc" ] && [ ! -f "$d/init.zygote64.rc" ]; then
			sed '/^service zygote_secondary/,$d' "$d/init.zygote64_32.rc" > "$d/init.zygote64.rc"
		fi
	done
fi
# Android 8 and later: the EGL loader may take the first lib*_*.so in vendor/lib64/egl; the
# emulator's host-GPU libraries (*_emulation) need the emulator, ANGLE (*_angle, Android 12) needs
# Vulkan, which the emulator provides; SwiftShader needs neither.
E="$R/vendor/lib64/egl"
if [ "$API" -ge 26 ] && ls "$E"/*_swiftshader.so >/dev/null 2>&1; then
	mkdir -p "$R/.gd/egl-hidden"
	for f in "$E"/*_emulation.so "$E"/*_angle.so; do if [ -f "$f" ]; then mv "$f" "$R/.gd/egl-hidden/"; fi; done
fi
ln -sf gdstub "$R/.gd/bin/gdshell"; ln -sf gdstub "$R/.gd/bin/gdsh"; ln -sf gdstub "$R/.gd/bin/apexservice"
# Compiled code next to system jars and apps (oat directories): /system is read-only on a device,
# so attempts to delete these files fail there; here the directories are made read-only.
for d in system product system_ext vendor apex; do
	if [ -d "$R/$d" ]; then find "$R/$d" -type d -name oat -exec chmod -R a-w {} + 2>/dev/null || true; fi
done
# Android 11: the goldfish audio service handles the primary module itself and passes other
# modules to the generic wrapper (audio.<name>.*): the primary module is renamed "gd", which
# loads audio.gd.default (GuestDroid's HAL). (Later versions check AudioFlinger's lock order,
# which another module name trips; see below.)
if [ "$API" -eq 30 ] && [ -f "$R/.gd/lib/audio.primary.gd.so" ] && [ -d "$R/vendor/lib64/hw" ]; then
	cp "$R/.gd/lib/audio.primary.gd.so" "$R/vendor/lib64/hw/audio.gd.default.so"
	for f in "$R"/vendor/etc/primary_audio_policy_configuration.xml "$R"/vendor/etc/audio_policy_configuration.xml; do
		if [ -f "$f" ] && grep -q '<module name="primary"' "$f"; then sed -i 's|<module name="primary"|<module name="gd"|' "$f"; fi
	done
fi
# Android 12 and later: the image's audio HAL (goldfish) plays and records the primary module
# with the emulator's sound device. The generic legacy wrapper it ships for other modules takes its
# place, so the primary module is audio.primary.gd (GuestDroid's HAL) as in Android 8 to 11.
if [ "$API" -ge 31 ]; then
	for f in "$R"/vendor/lib64/hw/android.hardware.audio@*-impl.ranchu.so; do
		[ -f "$f" ] || continue
		legacy=$(dirname "$f")/android.hardware.audio.legacy@${f##*/android.hardware.audio@}
		O="$R/.gd/orig/vendor/lib64/hw/${f##*/}"
		[ -f "$legacy" ] || continue
		if [ ! -f "$O" ]; then mkdir -p "$(dirname "$O")"; cp "$f" "$O"; fi
		cmp -s "$legacy" "$f" || cp "$legacy" "$f"
	done
	# (An earlier GuestDroid version renamed the module.)
	for f in "$R"/vendor/etc/primary_audio_policy_configuration.xml "$R"/vendor/etc/audio_policy_configuration.xml; do
		if [ -f "$f" ] && grep -q '<module name="gd"' "$f"; then sed -i 's|<module name="gd"|<module name="primary"|' "$f"; fi
	done
	rm -f "$R/vendor/lib64/hw/audio.gd.default.so"
fi
# Shared storage (gd-run.sh binds /data/media at /storage/emulated): user 0's directories, and
# /storage/self/primary, which zygote would mount per app. Writable for every guest uid (the
# guest's access checks follow the mode bits).
for d in Alarms Android DCIM Documents Download Movies Music Notifications Pictures Podcasts Ringtones; do
	mkdir -p "$R/data/media/0/$d"
done
chmod 0777 "$R/data/media" "$R/data/media/0" "$R"/data/media/0/* 2>/dev/null || true
mkdir -p "$R/storage/emulated" "$R/storage/self"
[ -L "$R/storage/self/primary" ] || ln -sfn /storage/emulated/0 "$R/storage/self/primary"
# Android 11 and later: GuestDroid's AIDL vibrator service in place of the emulator's example
# service (which only logs); vibrations go to the host. The original is kept in .gd/orig.
if [ "$API" -ge 30 ] && [ -f "$R/.gd/lib/android.hardware.vibrator-service.gd" ]; then
	for f in "$R"/vendor/bin/hw/android.hardware.vibrator-service.example "$R"/apex/com.android.hardware.vibrator/bin/hw/android.hardware.vibrator-service.example; do
		[ -f "$f" ] || continue
		O="$R/.gd/orig/${f#"$R"/}"
		if [ ! -f "$O" ]; then mkdir -p "$(dirname "$O")"; cp "$f" "$O"; fi
		cmp -s "$R/.gd/lib/android.hardware.vibrator-service.gd" "$f" || { rm -f "$f"; cp "$R/.gd/lib/android.hardware.vibrator-service.gd" "$f"; }
		chmod 755 "$f"
	done
fi
# Pico TTS (7.0, 7.1): the image's 64-bit engine speaks nonsense (native/pico); GuestDroid's build
# from the last AOSP source replaces it. The original is kept in .gd/orig.
if [ -f "$R/.gd/lib/libttspico.so" ] && [ -f "$R/system/lib64/libttspico.so" ]; then
	f="$R/system/lib64/libttspico.so"
	O="$R/.gd/orig/system/lib64/libttspico.so"
	if [ ! -f "$O" ]; then mkdir -p "$(dirname "$O")"; cp "$f" "$O"; fi
	cmp -s "$R/.gd/lib/libttspico.so" "$f" || { rm -f "$f"; cp "$R/.gd/lib/libttspico.so" "$f"; chmod 644 "$f"; }
fi
# Host USB devices (UsbBridge, gdsup): nodes appear in /dev/bus/usb; the guest's USB host service
# runs with this feature.
mkdir -p "$R/dev/bus/usb"
if [ -d "$R/system/etc/permissions" ] && [ ! -f "$R/system/etc/permissions/android.hardware.usb.host.xml" ]; then
	printf '<?xml version="1.0" encoding="utf-8"?>\n<permissions>\n    <feature name="android.hardware.usb.host" />\n</permissions>\n' \
		> "$R/system/etc/permissions/android.hardware.usb.host.xml"
fi
# Android 12L and later: folding features follow the host's fold. Device states from a lid switch
# (gdsup's keyboard device: closed when the host is folded) and their postures (the overlay,
# config_device_state_postures); the fold's place comes from settings (display_features).
if [ "$API" -ge 32 ] && [ -d "$R/vendor/etc" ]; then
	mkdir -p "$R/vendor/etc/devicestate"
	cat > "$R/vendor/etc/devicestate/device_state_configuration.xml" <<'XML'
<?xml version="1.0" encoding="utf-8"?>
<device-state-config>
    <device-state>
        <identifier>0</identifier>
        <name>CLOSED</name>
        <conditions>
            <lid-switch><open>false</open></lid-switch>
        </conditions>
    </device-state>
    <device-state>
        <identifier>2</identifier>
        <name>OPENED</name>
        <conditions>
            <lid-switch><open>true</open></lid-switch>
        </conditions>
    </device-state>
</device-state-config>
XML
	if [ -f "$R/.gd/lib/GuestDroidFold.apk" ]; then
		mkdir -p "$R/vendor/overlay"
		cmp -s "$R/.gd/lib/GuestDroidFold.apk" "$R/vendor/overlay/GuestDroidFold.apk" || { rm -f "$R/vendor/overlay/GuestDroidFold.apk"; cp "$R/.gd/lib/GuestDroidFold.apk" "$R/vendor/overlay/GuestDroidFold.apk"; }
		chmod 644 "$R/vendor/overlay/GuestDroidFold.apk"
	fi
fi
# GuestDroid's input method (guestapp/input): a system app; Provisioner selects it.
if [ -f "$R/.gd/lib/GuestDroidInput.apk" ] && [ -d "$R/system/app" ]; then
	mkdir -p "$R/system/app/GuestDroidInput"
	if ! cmp -s "$R/.gd/lib/GuestDroidInput.apk" "$R/system/app/GuestDroidInput/GuestDroidInput.apk"; then
		rm -f "$R/system/app/GuestDroidInput/GuestDroidInput.apk"
		cp "$R/.gd/lib/GuestDroidInput.apk" "$R/system/app/GuestDroidInput/GuestDroidInput.apk"
		chmod 644 "$R/system/app/GuestDroidInput/GuestDroidInput.apk"
	fi
fi
# GuestDroid's network agent (guestapp/netagent): a privileged system app that registers the
# guest's network, so that apps see a connection. Images signed with release keys (Google APIs
# and Google Play images) deny it NETWORK_FACTORY: there it runs as an init service with the
# system uid instead (GDNET_SERVICE, in init.gd.rc).
GDNET_SERVICE=
if [ -f "$R/.gd/lib/GuestDroidNet.apk" ] && grep -q '^ro.build.tags=release-keys' "$R/system/build.prop"; then
	GDNET_SERVICE=1
	rm -rf "$R/system/priv-app/GuestDroidNet" "$R/system/etc/permissions/privapp-permissions-gdnet.xml"
elif [ -f "$R/.gd/lib/GuestDroidNet.apk" ] && [ -d "$R/system/priv-app" ]; then
	mkdir -p "$R/system/priv-app/GuestDroidNet"
	if ! cmp -s "$R/.gd/lib/GuestDroidNet.apk" "$R/system/priv-app/GuestDroidNet/GuestDroidNet.apk"; then
		rm -f "$R/system/priv-app/GuestDroidNet/GuestDroidNet.apk"
		cp "$R/.gd/lib/GuestDroidNet.apk" "$R/system/priv-app/GuestDroidNet/GuestDroidNet.apk"
		chmod 644 "$R/system/priv-app/GuestDroidNet/GuestDroidNet.apk"
	fi
	if [ -d "$R/system/etc/permissions" ]; then
		cat > "$R/system/etc/permissions/privapp-permissions-gdnet.xml" <<'XML'
<?xml version="1.0" encoding="utf-8"?>
<permissions>
    <privapp-permissions package="io.github.aaron_gh.guestdroid.net">
        <permission name="android.permission.CONNECTIVITY_INTERNAL"/>
    </privapp-permissions>
</permissions>
XML
	fi
fi
# Android 14 and later: ART refuses writable dex files (APKs and JARs) for apps that target 14
# (with proot patch 0112). Each start: proot's fake root makes files writable during a call, and a
# killed guest can leave them so.
if [ "$API" -ge 34 ]; then
	for d in system product system_ext vendor apex; do
		if [ -d "$R/$d" ]; then find "$R/$d" -type f \( -name '*.apk' -o -name '*.jar' \) -perm -200 -exec chmod a-w {} + 2>/dev/null || true; fi
	done
	rm -f "$R/.gd/dex-readonly"
fi
# GuestDroid HAL modules (installed into .gd/lib by the app).
HW="$R/system/lib64/hw"
if [ "$API" -ge 26 ] && [ -d "$R/vendor/lib64" ]; then HW="$R/vendor/lib64/hw"; fi
mkdir -p "$HW"
for f in "$R"/.gd/lib/*.gd.so; do [ -f "$f" ] && cp "$f" "$HW/"; done
rm -rf "$R/dev/qemu_pipe"
# init writes its log to /dev/kmsg, which gdsup reads.
rm -f "$R/dev/kmsg" # gdsup makes it a FIFO (-k)
: > "$R/dev/.coldboot_done"
# Android 16 and later: libbinder uses freeze notifications (which gdsup answers) only when the
# driver reports the feature; Android 17's camera service requires them.
if [ "$API" -ge 36 ]; then mkdir -p "$R/dev/binderfs/features"; echo 1 > "$R/dev/binderfs/features/freeze_notification"; fi
# Kernel command line seen by the guest (bound over /proc/cmdline).
# Emulated selinuxfs (bound at /sys/fs/selinux; gdsup reports its statfs magic). Permissive,
# unknown classes allowed. gdsup (-S) replaces "create" and "access" with pseudo-terminals it
# answers; other transaction files read back nothing.
S="$R/.gd/selinuxfs"
rm -rf "$S"; mkdir -p "$S/booleans"
for f in create context load relabel member user validatetrans; do ln -s /dev/null "$S/$f"; done
ln -s /dev/null "$S/null"
echo 0 > "$S/enforce"; echo 30 > "$S/policyvers"; echo 1 > "$S/mls"
echo 0 > "$S/deny_unknown"; echo 0 > "$S/reject_unknown"; echo 0 > "$S/checkreqprot"
head -c 4096 /dev/zero > "$S/status"
{ head -c 4096 /dev/zero | tr '\0' ' '; printf 'ffffffff ffffffff 0 ffffffff 1 0\n'; } > "$S/access"
for f in "$S"/*; do [ -f "$f" ] && [ ! -L "$f" ] && chmod 666 "$f"; done
# SELinux process attributes (proot maps /proc/<pid>/attr/* here).
A="$R/.gd/selinux-attr"
rm -rf "$A"; mkdir -p "$A"
printf 'u:r:init:s0' > "$A/current"
for f in exec fscreate sockcreate keycreate prev; do : > "$A/$f"; done
chmod 666 "$A"/*
echo 24 > "$R/.gd/mmap_rnd_bits"; echo 16 > "$R/.gd/mmap_rnd_compat_bits"; echo 2 > "$R/.gd/kptr_restrict"
# Android 8: NetworkManagementService enables bandwidth control (which NetworkPolicyManagerService
# waits for) only when /proc/net/xt_qtaguid/ctrl exists; recent kernels have no xt_qtaguid.
# Socket tags written to ctrl are discarded; the statistics files have headers and no rows.
Q="$R/.gd/xt_qtaguid"
mkdir -p "$Q"
ln -sf /dev/null "$Q/ctrl"
echo "idx iface acct_tag_hex uid_tag_int cnt_set rx_bytes rx_packets tx_bytes tx_packets rx_tcp_bytes rx_tcp_packets rx_udp_bytes rx_udp_packets rx_other_bytes rx_other_packets tx_tcp_bytes tx_tcp_packets tx_udp_bytes tx_udp_packets tx_other_bytes tx_other_packets" > "$Q/stats"
echo "ifname total_skb_rx_bytes total_skb_rx_packets total_skb_tx_bytes total_skb_tx_packets" > "$Q/iface_stat_fmt"
: > "$Q/iface_stat_all"
# Goldfish acceleration is experimental and only packaged for Android 7.0/7.1 arm64.
# Keep exact backups so turning the option off restores the image's original emulator libraries.
GOLD_FISH=0
GOLD_FISH_DIR="$R/.gd/orig/system/lib64"
GOLD_FISH_LIBS="libOpenglSystemCommon.so libGLESv1_enc.so libGLESv2_enc.so lib_renderControl_enc.so libc++_shared.so"
rm -f "$R/.gd/goldfish-active"
if [ "${GD_GOLDFISH:-0}" = "1" ]; then
	if { [ "$API" -eq 24 ] || [ "$API" -eq 25 ]; } && [ -d "$R/system/lib64" ]; then
		GOLD_FISH_READY=1
		for f in $GOLD_FISH_LIBS; do
			if [ ! -s "$R/.gd/lib/$f" ]; then GOLD_FISH_READY=0; fi
		done
		if [ "$GOLD_FISH_READY" -eq 1 ]; then
			mkdir -p "$GOLD_FISH_DIR"
			for f in $GOLD_FISH_LIBS; do
				if [ -f "$R/system/lib64/$f" ] && [ ! -e "$GOLD_FISH_DIR/$f" ]; then
					cp "$R/system/lib64/$f" "$GOLD_FISH_DIR/$f"
				elif [ ! -f "$R/system/lib64/$f" ]; then
					: > "$GOLD_FISH_DIR/$f.created"
				fi
				cp "$R/.gd/lib/$f" "$R/system/lib64/$f"
				chmod 0644 "$R/system/lib64/$f"
			done
			GOLD_FISH=1
			: > "$R/.gd/goldfish-active"
		else
			echo "Goldfish disabled: packaged guest encoder libraries are incomplete."
		fi
	else
		echo "Goldfish disabled: only Android 7.0/7.1 arm64 guest images are supported."
	fi
fi

if [ "$GOLD_FISH" -eq 0 ]; then
	for f in $GOLD_FISH_LIBS; do
		if [ -f "$GOLD_FISH_DIR/$f" ]; then
			cp "$GOLD_FISH_DIR/$f" "$R/system/lib64/$f"
		elif [ -f "$GOLD_FISH_DIR/$f.created" ]; then
			rm -f "$R/system/lib64/$f"
		fi
	done
fi

# qemu=1 selects the Android guest's Goldfish EGL emulation stack when enabled. The default
# qemu.gles=0 continues to use libGLES_android and the existing software display path.
echo "qemu=1 qemu.gles=$GOLD_FISH androidboot.hardware=gd androidboot.selinux=permissive androidboot.gd.loglevel=${GD_LOGLEVEL:-5} androidboot.gd.density=${GD_DENSITY:-320}" > "$R/.gd/cmdline"
# No ueventd: device nodes are bound in by proot.
# (init.rc moved to /system/etc/init/hw in Android 11.)
for f in "$R/init.rc" "$R/system/etc/init/hw/init.rc"; do
	if [ -f "$f" ] && [ ! -L "$f" ]; then sed -i 's/^    start ueventd$/    # gd: start ueventd/' "$f"; fi
done
# Android 13 and later: privileged permission allowlists of APEX apps are matched through apexd,
# which does not run; violations are logged instead of stopping the system.
if [ "$API" -ge 33 ]; then
	for f in "$R/vendor/build.prop" "$R/system_ext/etc/build.prop" "$R/product/etc/build.prop" "$R/system/build.prop"; do
		if [ -f "$f" ] && grep -q '^ro.control_privapp_permissions=enforce$' "$f"; then
			sed -i 's/^ro.control_privapp_permissions=enforce$/ro.control_privapp_permissions=log/' "$f"
		fi
	done
fi
# Android 11 and later: init replaces the /data/user/0 symlink with a bind mount of /data/data,
# which only processes started after it see (gdsup resolves paths itself): the symlink stays.
if [ "$API" -ge 30 ]; then
	for f in "$R/system/etc/init/hw/init.rc"; do
		[ -f "$f" ] || continue
		sed -i -e 's|^\( *\)rm /data/user/0$|\1# gd: rm /data/user/0|' \
			-e 's|^\( *\)mkdir /data/user/0 \(.*\)$|\1# gd: mkdir /data/user/0 \2\n\1symlink /data/data /data/user/0|' \
			-e 's|^\( *\)mount none /data/data /data/user/0 bind rec$|\1# gd: mount none /data/data /data/user/0 bind rec|' "$f"
	done
	if [ -d "$R/data/user/0" ] && [ ! -L "$R/data/user/0" ]; then rmdir "$R/data/user/0" 2>/dev/null || true; fi
	mkdir -p "$R/data/user"
	[ -e "$R/data/user/0" ] || [ -L "$R/data/user/0" ] || ln -s /data/data "$R/data/user/0"
fi
# Android 11 and later: a service marked reboot_on_failure (the BoringSSL self test) that fails
# to start would shut the guest down.
if [ "$API" -ge 30 ]; then
	for f in "$R/system/etc/init/hw/init.rc" "$R"/system/etc/init/*.rc "$R"/vendor/etc/init/*.rc "$R"/apex/*/etc/*rc; do
		if [ -f "$f" ] && grep -q '^ *reboot_on_failure' "$f"; then sed -i 's/^\( *\)reboot_on_failure /\1# gd: reboot_on_failure /' "$f"; fi
	done
fi
# logd would take /dev/socket/logdw from gdsup's log sink.
# init parses every file in /system/etc/init, so disabled ones move out of it.
mkdir -p "$R/.gd/disabled-init"
# Process group directories left at the root by earlier starts (see gd-run.sh).
rm -rf "$R"/uid_[0-9]*
for f in logd.rc; do [ -f "$R/system/etc/init/$f" ] && mv "$R/system/etc/init/$f" "$R/.gd/disabled-init/"; done
[ -f "$R/system/etc/init/logd.rc.gd-disabled" ] && mv "$R/system/etc/init/logd.rc.gd-disabled" "$R/.gd/disabled-init/logd.rc"
# Android 8 and later: HALs the guest cannot provide (no module, or one that needs the emulator
# host) are removed from the vendor VINTF manifests, so clients get no service instead of waiting
# for it, and their services are not started.
if [ "$API" -ge 26 ]; then
	NOHAL="android.hardware.camera.provider android.hardware.gnss android.hardware.biometrics.fingerprint android.hardware.wifi android.hardware.wifi.supplicant android.hardware.wifi.hostapd android.hardware.radio android.hardware.radio.deprecated android.hardware.radio.config android.hardware.broadcastradio"
	# Android 13 and later: the radio HALs (AIDL) as well; declared, telephony waits for them.
	NOHAL="$NOHAL android.hardware.radio.data android.hardware.radio.ims android.hardware.radio.ims.media android.hardware.radio.messaging android.hardware.radio.modem android.hardware.radio.network android.hardware.radio.sap android.hardware.radio.sim android.hardware.radio.voice"
	# Android 11 and later: the image's gralloc (allocator and mapper 3.0 or later) allocates from
	# the emulator host; Android 10's gralloc 2.0 HALs over gralloc.default take their place.
	if [ "$API" -ge 30 ] && [ -d "$R/.gd/gralloc2" ]; then
		NOHAL="$NOHAL android.hardware.graphics.allocator android.hardware.graphics.mapper"
		for f in "$R"/vendor/etc/init/*graphics.allocator*; do if [ -f "$f" ]; then mv "$f" "$R/.gd/disabled-init/"; fi; done
		(cd "$R/.gd/gralloc2" && find . -type f) | while read -r f; do
			mkdir -p "$(dirname "$R/vendor/$f")"; cp "$R/.gd/gralloc2/$f" "$R/vendor/$f"
		done
		chmod 755 "$R/vendor/bin/hw/android.hardware.graphics.allocator@2.0-service"
		# Their libhidltransport.so is part of libhidlbase.so from Android 11 (native/libhidltransport).
		cp "$R/.gd/lib/libhidltransport.so" "$R/vendor/lib64/"
		GRALLOC2=1
	fi
	# Android 14 and later: the image's composer is the AIDL composer3 of the emulator host;
	# Android 10's composer 2.1 HAL loads hwcomposer.gd instead.
	if [ "$API" -ge 34 ] && [ -d "$R/.gd/composer21" ]; then
		NOHAL="$NOHAL android.hardware.graphics.composer3"
		for f in "$R"/vendor/etc/init/*composer3* "$R"/vendor/etc/init/*hwc3*; do if [ -f "$f" ]; then mv "$f" "$R/.gd/disabled-init/"; fi; done
		(cd "$R/.gd/composer21" && find . -type f) | while read -r f; do
			mkdir -p "$(dirname "$R/vendor/$f")"; cp "$R/.gd/composer21/$f" "$R/vendor/$f"
		done
		chmod 755 "$R/vendor/bin/hw/android.hardware.graphics.composer@2.1-service"
		COMPOSER21=1
	fi
	# Android 11 and later: the image's sensors HAL reads the emulator's goldfish pipe and aborts;
	# its example power service does not link; atrace needs tracefs, which the guest does not see.
	if [ "$API" -ge 30 ]; then
		NOHAL="$NOHAL android.hardware.sensors android.hardware.power android.hardware.atrace"
		for f in "$R"/vendor/etc/init/*sensors* "$R"/vendor/etc/init/power-default.rc "$R"/vendor/etc/init/*atrace*; do if [ -f "$f" ]; then mv "$f" "$R/.gd/disabled-init/"; fi; done
	fi
	# Android 12 and later: the Bluetooth HAL needs an emulator device; without the feature the
	# framework does not start Bluetooth.
	if [ "$API" -ge 31 ]; then
		NOHAL="$NOHAL android.hardware.bluetooth android.hardware.bluetooth.audio"
		for f in "$R"/vendor/etc/init/*bluetooth*; do if [ -f "$f" ]; then mv "$f" "$R/.gd/disabled-init/"; fi; done
		mkdir -p "$R/.gd/disabled-permissions"
		for f in "$R"/vendor/etc/permissions/android.hardware.bluetooth*.xml "$R"/system/etc/permissions/android.hardware.bluetooth*.xml; do
			if [ -f "$f" ]; then mv "$f" "$R/.gd/disabled-permissions/"; fi
		done
		# The Bluetooth app aborts without the HAL and restarts without end.
		# (Android 13 and later: in the btservices APEX.)
		# (Android 16 also declares the feature in handheld_core_hardware.xml.)
		for f in "$R"/vendor/etc/permissions/handheld_core_hardware.xml "$R"/system/etc/permissions/handheld_core_hardware.xml; do
			if [ -f "$f" ] && grep -q '^ *<feature name="android.hardware.bluetooth" />' "$f"; then
				sed -i 's|^\( *\)<feature name="android.hardware.bluetooth" />|\1<!-- gd: <feature name="android.hardware.bluetooth" /> -->|' "$f"
			fi
		done
		for d in "$R/system/app/Bluetooth" "$R"/apex/com.android.btservices/app/Bluetooth* "$R"/apex/com.android.bt/app/Bluetooth*; do
			if [ -d "$d" ]; then mkdir -p "$R/.gd/disabled-apps"; rm -rf "$R/.gd/disabled-apps/${d##*/}"; mv "$d" "$R/.gd/disabled-apps/"; fi
		done
	fi
	for m in "$R"/vendor/manifest.xml "$R"/vendor/etc/vintf/manifest.xml "$R"/vendor/etc/vintf/manifest/*.xml "$R"/vendor/etc/vintf/manifest/*.gd-orig; do
		case "$m" in
		*.gd-orig) rm -f "$m"; continue ;; # old backup location (libvintf reads all files)
		*/gd-*) continue ;;                # GuestDroid's own fragments
		esac
		[ -f "$m" ] || continue
		O="$R/.gd/orig/${m#"$R"/}"
		if [ ! -f "$O" ]; then mkdir -p "$(dirname "$O")"; if [ -f "$m.gd-orig" ]; then mv "$m.gd-orig" "$O"; else cp "$m" "$O"; fi; fi
		awk -v drop="$NOHAL" '
			BEGIN { n = split(drop, d, " "); for (i = 1; i <= n; i++) skip["<name>" d[i] "</name>"] = 1 }
			/<hal[ >]/ { inhal = 1; buf = ""; keep = 1 }
			inhal {
				buf = buf $0 "\n"
				t = $0; gsub(/^[ \t]+|[ \t]+$/, "", t)
				if (t in skip) keep = 0
				if ($0 ~ /<\/hal>/) { inhal = 0; if (keep) printf "%s", buf }
				next
			}
			{ print }' "$O" > "$m"
	done
	for f in "$R"/vendor/etc/init/*camera.provider* "$R"/vendor/etc/init/*gnss* "$R"/vendor/etc/init/*fingerprint* \
		"$R"/vendor/etc/init/*wifi* "$R"/vendor/etc/init/hostapd*; do
		if [ -f "$f" ]; then mv "$f" "$R/.gd/disabled-init/"; fi
	done
fi
# Android 17: libui allocates and maps only through gralloc 4 or 5; GuestDroid's gralloc 5
# (native/gralloc5: an IAllocator service and mapper.gd.so) takes the place of the image's.
if [ "$API" -ge 37 ] && [ -f "$R/.gd/lib/mapper.gd.so" ]; then
	# The image's allocator (minigbm, defined in its device rc files too) needs the emulator's GPU.
	for f in "$R"/vendor/etc/init/allocator.rc "$R"/vendor/etc/init/hw/init.ranchu.rc; do
		if [ -f "$f" ] && ! grep -q '# gd: allocator disabled' "$f"; then
			sed -i 's|^\(service vendor\.graphics\.allocator .*\)$|\1\n    # gd: allocator disabled\n    disabled|' "$f"
		fi
	done
	# Android 10's gralloc 2.0 mapper stays for the composer service; its allocator goes.
	for f in "$R"/vendor/etc/init/android.hardware.graphics.allocator@2.0-service.rc; do if [ -f "$f" ]; then mv "$f" "$R/.gd/disabled-init/"; fi; done
	cp "$R/.gd/lib/mapper.gd.so" "$R/vendor/lib64/hw/"
	cp "$R/.gd/lib/android.hardware.graphics.allocator-service.gd" "$R/vendor/bin/hw/"
	chmod 755 "$R/vendor/bin/hw/android.hardware.graphics.allocator-service.gd"
	cat > "$R/vendor/etc/init/android.hardware.graphics.allocator-service.gd.rc" <<'RC5'
service vendor.graphics.allocator-gd /vendor/bin/hw/android.hardware.graphics.allocator-service.gd
    class hal animation
    interface aidl android.hardware.graphics.allocator.IAllocator/default
    user system
    group graphics
    onrestart restart surfaceflinger
RC5
	mkdir -p "$R/vendor/etc/vintf/manifest"
	cat > "$R/vendor/etc/vintf/manifest/gd-gralloc5.xml" <<'XML'
<manifest version="1.0" type="device">
    <hal format="aidl">
        <name>android.hardware.graphics.allocator</name>
        <version>2</version>
        <interface>
            <name>IAllocator</name>
            <instance>default</instance>
        </interface>
    </hal>
    <hal format="native">
        <name>mapper</name>
        <version>5.0</version>
        <interface>
            <instance>gd</instance>
        </interface>
    </hal>
</manifest>
XML
fi
if [ -n "${COMPOSER21:-}" ]; then
	cat > "$R/vendor/etc/vintf/manifest/gd-composer21.xml" <<XML
<manifest version="1.0" type="device">
    <hal format="hidl">
        <name>android.hardware.graphics.composer</name>
        <transport>hwbinder</transport>
        <version>2.1</version>
        <interface>
            <name>IComposer</name>
            <instance>default</instance>
        </interface>
    </hal>
</manifest>
XML
fi
if [ -n "${GRALLOC2:-}" ]; then
	# Android 12's matrix asks for mapper 2.1 or later; the 2.0 implementation answers 2.0 clients.
	MV=2.0; if [ "$API" -ge 31 ]; then MV=2.1; fi
	mkdir -p "$R/vendor/etc/vintf/manifest"
	cat > "$R/vendor/etc/vintf/manifest/gd-gralloc2.xml" <<XML
<manifest version="1.0" type="device">
    <hal format="hidl">
        <name>android.hardware.graphics.allocator</name>
        <transport>hwbinder</transport>
        <version>2.0</version>
        <interface>
            <name>IAllocator</name>
            <instance>default</instance>
        </interface>
    </hal>
    <hal format="hidl">
        <name>android.hardware.graphics.mapper</name>
        <transport arch="32+64">passthrough</transport>
        <version>$MV</version>
        <interface>
            <name>IMapper</name>
            <instance>default</instance>
        </interface>
    </hal>
</manifest>
XML
fi
cat > "$R/init.gd.rc" <<'RC'
# GuestDroid device configuration (ro.hardware=gd).
RC
# Android 7 imports these in mount_all, which the guest does not run; later versions parse them itself.
if [ "$API" -le 25 ]; then
	printf '# mount_all normally imports these after mounting /system.\nimport /system/etc/init\nimport /vendor/etc/init\n' >> "$R/init.gd.rc"
fi
cat >> "$R/init.gd.rc" <<'RC'

on early-init
    loglevel ${ro.boot.gd.loglevel:-5}
    setprop ro.sf.lcd_density ${ro.boot.gd.density:-320}
    # netd is a stub: no fwmarkd, so bionic must not route socket calls through it.
    export ANDROID_NO_USE_FWMARK_CLIENT 1

on post-fs-data
    # No radio: rild without a library path waits instead of restarting every 5 seconds.
    setprop rild.libpath ""
    setprop vendor.rild.libpath ""
    # Per-user directories that vold creates for user 0 (cryptfs init_user0).
    mkdir /data/data 0771 system system
    mkdir /data/user_de 0711 system system
    mkdir /data/user_de/0 0771 system system
    mkdir /data/misc_ce 01771 system misc
    mkdir /data/misc_ce/0 01771 system misc
    mkdir /data/misc_de 01771 system misc
    mkdir /data/misc_de/0 01771 system misc
    mkdir /data/system_ce 0770 system system
    mkdir /data/system_ce/0 0770 system system
    mkdir /data/system_de 0770 system system
    mkdir /data/system_de/0 0770 system system
    mkdir /data/media/0 0770 media_rw media_rw
    mkdir /data/misc/profiles/cur/0 0771 system system
    mkdir /data/misc/user/0 0771 root root

# Command channel into the running guest (tools/gdcmd.sh).
service gdshell /.gd/bin/gdshell
    class core
    user root
    socket gdshell stream 0660 root root

on boot
    # No mount_all: /data is a directory of the host app. Start the main class as an
    # unencrypted device does.
    trigger nonencrypted

RC
if [ -n "$GDNET_SERVICE" ]; then
	cat >> "$R/init.gd.rc" <<'RC'

service gdnet /system/bin/app_process /system/bin io.github.aaron_gh.guestdroid.net.NetMain
    user system
    group system inet
    setenv CLASSPATH /.gd/lib/GuestDroidNet.apk
    oneshot

on property:sys.boot_completed=1
    start gdnet
RC
fi
# HAL modules: the image's ranchu modules that need no emulator host, GuestDroid's (gd), and the
# software keystore. The ranchu power and sensors modules of Android 8 and later use the
# emulator's qemud channels.
if [ "$API" -le 25 ]; then HALS="gatekeeper=ranchu keystore=ranchu power=ranchu"
else HALS="gatekeeper=ranchu keystore=default power=gd sensors=gd"; fi
# Earlier GuestDroid versions moved DeviceLockController out (Android 14): back in place.
for d in "$R"/.gd/disabled-apps/DeviceLockController*; do
	if [ -d "$d" ] && [ -d "$R/apex/com.android.devicelock/priv-app" ]; then mv "$d" "$R/apex/com.android.devicelock/priv-app/"; fi
done
# Android 14 and later: bpfloader cannot load anything in an app and exits before it reports
# completion; the pins are gdsup's stand-ins (gd-run.sh), so completion is reported here.
if [ "$API" -ge 34 ]; then
	# (Android 15: netbpfload, defined in /system and in the Tethering module's rc files.)
	for f in "$R/system/etc/init/bpfloader.rc" "$R/system/etc/init/netbpfload.rc"; do
		if [ -f "$f" ] && ! grep -q '^# gd: comments only' "$f"; then mv "$f" "$R/.gd/disabled-init/"; fi
	done
	# Android 17's network statistics library reads the release line of netbpfload.rc (and aborts
	# without it): its comments stay.
	if [ -f "$R/.gd/disabled-init/netbpfload.rc" ]; then
		{ grep '^#' "$R/.gd/disabled-init/netbpfload.rc"; echo '# gd: comments only'; } > "$R/system/etc/init/netbpfload.rc"
	fi
	for f in "$R"/apex/com.android.tethering/etc/netbpfload.*rc; do
		if [ -f "$f" ]; then mv "$f" "$R/.gd/disabled-init/tethering-${f##*/}"; fi
	done
	printf '\non load_bpf_programs\n    setprop bpf.progs_loaded 1\n' >> "$R/init.gd.rc"
	# Android 17: netd is disabled until the loader has run, which starts it.
	printf '\non load-bpf-programs\n    setprop bpf.progs_loaded 1\n    start netd\n' >> "$R/init.gd.rc"
fi
# Android 14 and later: the EGL loader takes only the library named by these properties.
if [ "$API" -ge 34 ] && [ -f "$R/vendor/lib64/egl/libEGL_swiftshader.so" ]; then HALS="$HALS egl=swiftshader"; fi
printf '\non early-init\n' >> "$R/init.gd.rc"
for h in $HALS; do printf '    setprop ro.hardware.%s %s\n' "${h%%=*}" "${h#*=}" >> "$R/init.gd.rc"; done
# Android 9 and later: Codec2 allocates linear buffers from /dev/ion, or else from
# /dev/dma_heap/system; recent kernels have no ION, and apps cannot reach the host's DMA heaps.
# gdsup answers for /dev/ion (a plain file here). Without it decoders fail to start (Ogg sounds
# in SoundPool, such as TalkBack's) and MediaCodec crashed its caller on 9 to 11 (system_server,
# for UI sounds): OMX codecs instead there where the image has them.
if [ "$API" -ge 28 ]; then [ -e "$R/dev/ion" ] || : > "$R/dev/ion"; chmod 666 "$R/dev/ion"; fi
if [ "$API" -ge 28 ] && [ "$API" -le 30 ] && ! ls "$R"/system/lib64/libstagefright_soft_*.so >/dev/null 2>&1; then
	if [ -f "$R/.gd/disabled-init/media_codecs_c2.xml" ]; then mv "$R/.gd/disabled-init/media_codecs_c2.xml" "$R/vendor/etc/"; fi
	M="$R/apex/com.android.media.swcodec/etc/media_codecs.xml"
	if [ -f "$R/.gd/orig/${M#"$R"/}" ]; then cp "$R/.gd/orig/${M#"$R"/}" "$M"; fi
elif [ "$API" -ge 28 ] && [ "$API" -le 30 ]; then
	printf '    setprop debug.stagefright.ccodec 0\n    setprop debug.stagefright.omx_default_rank 0\n' >> "$R/init.gd.rc"
	# Android 9 lists Codec2 components from this file regardless.
	if [ -f "$R/vendor/etc/media_codecs_c2.xml" ]; then mv "$R/vendor/etc/media_codecs_c2.xml" "$R/.gd/disabled-init/"; fi
	# Android 11 lists them with the software codec APEX: its c2.* entries are left out.
	M="$R/apex/com.android.media.swcodec/etc/media_codecs.xml"
	if [ -f "$M" ]; then
		O="$R/.gd/orig/${M#"$R"/}"
		if [ ! -f "$O" ]; then mkdir -p "$(dirname "$O")"; cp "$M" "$O"; fi
		awk '
			/<MediaCodec name="c2\./ { skip = 1 }
			skip { if ($0 ~ /<\/MediaCodec>/ || $0 ~ /\/>[ \t]*$/ && $0 ~ /<MediaCodec /) skip = 0; next }
			{ print }' "$O" > "$M"
	fi
fi
# Android 12 and later: SurfaceFlinger's RenderEngine with the plain GLES backend (the Skia ones
# crash on SwiftShader).
if [ "$API" -ge 31 ]; then printf '    setprop debug.renderengine.backend gles\n' >> "$R/init.gd.rc"; fi
# Android 15 and later: RenderEngine has only Skia backends, which crash on SwiftShader during the
# boot animation (with shader cache priming and background blur on).
if [ "$API" -ge 35 ]; then printf '    setprop service.sf.prime_shader_cache 0\n    setprop ro.surface_flinger.supports_background_blur 0\n    setprop debug.sf.nobootanimation 1\n' >> "$R/init.gd.rc"; fi
# Slow hosts: the system server's watchdog and ANR timeouts scale with ro.hw_timeout_multiplier
# (emulator images set 3). Under proot a first boot on a slow phone outlasts them and the
# framework restarts; 10 keeps it running.
if [ -f "$R/vendor/build.prop" ]; then
	if grep -q '^ro.hw_timeout_multiplier=' "$R/vendor/build.prop"; then
		grep -q '^ro.hw_timeout_multiplier=10$' "$R/vendor/build.prop" || \
			sed -i 's/^ro.hw_timeout_multiplier=.*/ro.hw_timeout_multiplier=10/' "$R/vendor/build.prop"
	else
		printf 'ro.hw_timeout_multiplier=10\n' >> "$R/vendor/build.prop"
	fi
fi
# Android 9 and later (debuggable builds): llkd kills processes whose threads stay in state D for
# 10 minutes, as threads waiting on gdsup do (binder reads).
printf '    setprop ro.llk.enable false\n    setprop ro.khungtask.enable false\n' >> "$R/init.gd.rc"
# Android 11 and later: zygote isolates app data through /data_mirror bind mounts, which the guest
# does not have.
if [ "$API" -ge 30 ]; then printf '    setprop persist.zygote.app_data_isolation false\n' >> "$R/init.gd.rc"; fi
# Android 11 and later: init sets this when it mounts an unencrypted /data (the guest has no
# mount_all); without it the framework treats storage as encrypted and locked, and Settings'
# CryptKeeper takes the home screen.
if [ "$API" -ge 30 ]; then printf '    setprop ro.crypto.state unencrypted\n' >> "$R/init.gd.rc"; fi
# Android 11 and later: Treble stays on, so the framework checks the kernel against the VINTF
# compatibility matrix of the vendor's target level. The guest is shown a kernel version from
# that matrix (gdsup -u, .gd/kernel-release) and a /proc/config.gz with the options it requires.
rm -f "$R/.gd/kernel-release" "$R/.gd/config.gz"
if [ "$API" -ge 30 ]; then
	LEVEL=$(cat "$R"/vendor/etc/vintf/manifest.xml "$R"/vendor/manifest.xml 2>/dev/null | sed -n 's/.*target-level="\([0-9]*\)".*/\1/p' | sort -n | tail -1)
	CM="$R/system/etc/vintf/compatibility_matrix.$LEVEL.xml"
	if [ -n "$LEVEL" ] && [ -f "$CM" ]; then
		awk -f "$(dirname "$0")/vintf-kernel.awk" "$CM" > "$R/.gd/kernel-config"
		sed -n '1s/^version //p' "$R/.gd/kernel-config" > "$R/.gd/kernel-release"
		sed '1d' "$R/.gd/kernel-config" | gzip -c > "$R/.gd/config.gz"
		rm -f "$R/.gd/kernel-config"
	fi
fi
# Android 9 and later: the JDWP agent of debuggable processes connects to the abstract socket
# @jdwp-control, which is the host adbd's (abstract sockets are shared with the host), and retries
# without end. No JDWP in the guest.
if [ "$API" -ge 28 ]; then printf '    setprop dalvik.vm.jdwp-provider none\n' >> "$R/init.gd.rc"; fi
# Android 8 and later: with Treble on, the framework checks the host kernel against its
# compatibility matrix (4.x kernels) and shows "There's an internal problem with your device".
# Only the framework reads this property.
# From Android 11, linkerconfig reads it too (a legacy linker configuration without APEX and VNDK
# namespaces when it is false), so there it stays true.
if [ "$API" -ge 26 ] && [ "$API" -le 29 ] && grep -q '^ro.treble.enabled=true$' "$R/system/build.prop"; then
	sed -i 's/^ro.treble.enabled=true$/ro.treble.enabled=false/' "$R/system/build.prop"
elif [ "$API" -ge 30 ] && grep -q '^ro.treble.enabled=false$' "$R/system/build.prop"; then
	sed -i 's/^ro.treble.enabled=false$/ro.treble.enabled=true/' "$R/system/build.prop"
fi
# Android 10 and later: APEX modules are unpacked at /apex at install time, so apexd (which mounts
# them) does not run; init waits for its status.
if [ "$API" -ge 29 ]; then
	# Android 10 waits for "ready"; 11 and later wait for "activated" in post-fs-data, and apexd
	# reports "ready" later.
	if [ "$API" -le 29 ]; then printf '    setprop apexd.status ready\n' >> "$R/init.gd.rc"
	else printf '    setprop apexd.status activated\n' >> "$R/init.gd.rc"; fi
	# ueventd skips its coldboot of the host's /sys; init waits 60 s for this otherwise.
	printf '    setprop ro.cold_boot_done true\n' >> "$R/init.gd.rc"
	# Android 14 and later: libvintf reads the vendor APEXes' HAL fragments (/apex/apex-info-list.xml) only
	# once this is set; servicemanager reads them before init sets it.
	if [ "$API" -ge 34 ]; then printf '    setprop apex.all.ready true\n' >> "$R/init.gd.rc"; fi
	# Links from earlier GuestDroid versions (the linker refuses symbolic links there).
	rm -f "$R/linkerconfig/ld.config.txt" "$R/linkerconfig/apex.libraries.config.txt"
	# apexd's binder service, which PackageManagerService requires (gdstub: no packages).
	printf '\nservice gdapex /.gd/bin/apexservice\n    class core\n    user root\n' >> "$R/init.gd.rc"
	# Android 13 and later: the radio services (the emulator's modem) go with their declarations.
	if [ "$API" -ge 33 ]; then
		for f in "$R"/vendor/etc/init/android.hardware.radio.ranchu.rc; do if [ -f "$f" ]; then mv "$f" "$R/.gd/disabled-init/"; fi; done
		for f in "$R"/vendor/etc/init/*.rc "$R"/vendor/etc/init/hw/*.rc; do
			if [ -f "$f" ] && grep -q '^service vendor.ril-daemon ' "$f" && ! grep -q '# gd: ril disabled' "$f"; then
				sed -i 's|^\(service vendor\.ril-daemon .*\)$|\1\n    # gd: ril disabled\n    disabled|' "$f"
			fi
		done
	fi
	# Android 16: HAL modules (vendor APEX) that need emulator devices: UWB (its HAL panics) and
	# Thread network (its feature, declared in the module, starts a service that needs a TUN
	# interface). They move out of /apex and its list.
	if [ "$API" -ge 36 ]; then
		for m in com.android.hardware.uwb com.android.hardware.threadnetwork; do
			for d in "$R/apex/$m" "$R/apex/$m"@*; do
				if [ -d "$d" ]; then mkdir -p "$R/.gd/disabled-apex"; rm -rf "$R/.gd/disabled-apex/${d##*/}"; mv "$d" "$R/.gd/disabled-apex/"; fi
			done
			if [ -f "$R/apex/apex-info-list.xml" ]; then sed -i "/moduleName=\"$m\"/d" "$R/apex/apex-info-list.xml"; fi
		done
	fi
	# Android 16: libvintf takes the HAL fragments of APEX modules by their partition attribute.
	L="$R/apex/apex-info-list.xml"
	if [ "$API" -ge 36 ] && [ -f "$L" ] && ! grep -q ' partition=' "$L"; then
		sed -i -e 's|\(preinstalledModulePath="/system/apex/[^"]*"\)|\1 partition="SYSTEM"|' \
			-e 's|\(preinstalledModulePath="/system_ext/apex/[^"]*"\)|\1 partition="SYSTEM_EXT"|' \
			-e 's|\(preinstalledModulePath="/product/apex/[^"]*"\)|\1 partition="PRODUCT"|' \
			-e 's|\(preinstalledModulePath="/vendor/apex/[^"]*"\)|\1 partition="VENDOR"|' \
			-e 's|\(preinstalledModulePath="/odm/apex/[^"]*"\)|\1 partition="ODM"|' "$L"
	fi
	# Android 16: keystore2 reads the active APEX modules (IApexService) in post-fs-data, which
	# init waits for (keystore.module_hash.sent) before it starts the core class.
	if [ "$API" -ge 36 ]; then printf '\non post-fs\n    start gdapex\n' >> "$R/init.gd.rc"; fi
	if [ "$API" -ge 30 ]; then
		printf '\non boot\n    setprop apexd.status ready\n' >> "$R/init.gd.rc"
		# init starts (Android 12: restarts, after clearing the status) apexd in post-fs-data and
		# waits for "activated": this apexd only reports that.
		printf '\nservice apexd /system/bin/setprop apexd.status activated\n    oneshot\n    disabled\n    user root\n' >> "$R/init.gd.rc"
	fi
	if [ -f "$R/system/etc/init/apexd.rc" ]; then mv "$R/system/etc/init/apexd.rc" "$R/.gd/disabled-init/"; fi
fi
if [ -n "${GD_PROBE:-}" ]; then
cat >> "$R/init.gd.rc" <<'RC'

service gdprobe /system/bin/sh /.gd/probe.sh
    class core
    oneshot
    user system
RC
cat > "$R/.gd/probe.sh" <<'SH'
log -t gdprobe "uid=$(id -u) qemu=$(getprop ro.kernel.qemu) hw=$(getprop ro.hardware)"
stat -c "%u:%g %a %n" /dev/__properties__ /dev/__properties__/properties_serial 2>&1 | while read l; do log -t gdprobe "$l"; done
ls -la /dev/__properties__ 2>&1 | head -3 | while read l; do log -t gdprobe "$l"; done
cat /dev/__properties__/properties_serial > /dev/null 2>/data/gdprobe.err; log -t gdprobe "read: $? $(cat /data/gdprobe.err)"
SH
fi
chmod 750 "$R/init.gd.rc"
echo "Prepared $R"
