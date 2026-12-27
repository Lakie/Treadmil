# П4 на R804: вивід перевірок лише для читання, 27.12.2026

Команди з розділу 3 `stage4-system-procedure.md`. У розділи нічого не записано. П4-9 (перезавантаження) і П4-16 (Loader) виконано окремо, результат у розділі «П4-9 і П4-16» наприкінці.

## Критерії Go

| № | Критерій | Стан |
|---|---|---|
| 1 | veritymode порожній, `/system` з `by-name/system`, у fstab немає `verify` | Виконано |
| 2 | `/system` — ext4, вільно ≥ 10 МБ | Виконано: ext4, вільно 455 МБ |
| 3 | Звідки `0777` на `ttyS3` | Виконано: `/ueventd.rk30board.rc:57`. У `init*.rc` рядків про `ttyS3` немає, також у `/system/etc/*.sh` і `/system/bin/*.sh`. Пізнього `chmod` не знайдено, тож варіант A можливий |
| 4 | md5 `boot` і `system` однакові до й після перезавантаження | **Не виконано для `system`**: `boot` збігається, `system` різниться на 8 байтів суперблока ext4. Див. «П4-9 і П4-16» |
| 5 | Є `restorecon` і `md5sum` | Виконано |

md5 до перезавантаження:

- `boot`: `557a00561722cad25f0750e9db13b8f1`
- `system`: `48bf489fcde54e78887fdf1342ca66ab`

## На що зважити

1. **Platform-сертифікат — не AOSP test-key, хоча `Owner` такий самий.** Критерій П4-15 перевіряє лише `Owner` і тут дав би хибне «так». SHA-256 на планшеті `2D:37:0C:21:…:7D:35:22`, а в `platform.x509.pem` з AOSP `android-6.0.1_r81` — `C8:A2:E9:BC:…:19:2A:B8`. Публічним ключем AOSP системний підпис не отримати. Порівнювати треба відбиток.
2. **`boot` має формат `KRNL`**, окремий розділ `kernel` є, теж `KRNL`. Для варіанта B потрібен шлях для `KRNL`.
3. **`sha256sum` на планшеті немає**, є `md5sum` і `sha1sum`.
4. `flash_recovery` в `init.rc` є (`class main`, `oneshot`), `install-recovery.sh` немає ні в `/system/bin`, ні в `/system/etc`. Місце для хука варіанта A вільне.
5. fstab має для `/system` прапорці `resize,check`. Байти розділу під час завантаження змінюються, але лише в суперблоці (див. «П4-9 і П4-16»).
6. `su` має setuid і відкритий для запуску; для uid застосунків відповідає `not allowed` (П7). Його не змінювали.

## Відхилення від команд

- П4-6: замість `adb shell … | od` використано `adb exec-out … | xxd`, щоб термінал не змінював двійкові дані.
- Додано `ls -l /dev/ttyS3` і повний перелік `toybox`.
- П4-11: APK агента 1084 з релізу.
- Шляхи на Mac скорочено. Серійних номерів і MAC-адрес у виводі немає; `ro.build.fingerprint` описує збірку, не конкретний пристрій.

## Вивід

```text

### П4-0
BN=/dev/block/platform/ff0f0000.rksdmmc/by-name

$ adb shell ls -l "$BN"
lrwxrwxrwx root     root              2011-01-01 04:00 backup -> /dev/block/mmcblk0p8
lrwxrwxrwx root     root              2011-01-01 04:00 baseparamer -> /dev/block/mmcblk0p13
lrwxrwxrwx root     root              2011-01-01 04:00 boot -> /dev/block/mmcblk0p6
lrwxrwxrwx root     root              2011-01-01 04:00 cache -> /dev/block/mmcblk0p9
lrwxrwxrwx root     root              2011-01-01 04:00 kernel -> /dev/block/mmcblk0p5
lrwxrwxrwx root     root              2011-01-01 04:00 kpanic -> /dev/block/mmcblk0p10
lrwxrwxrwx root     root              2011-01-01 04:00 metadata -> /dev/block/mmcblk0p12
lrwxrwxrwx root     root              2011-01-01 04:00 misc -> /dev/block/mmcblk0p3
lrwxrwxrwx root     root              2011-01-01 04:00 radical_update -> /dev/block/mmcblk0p14
lrwxrwxrwx root     root              2011-01-01 04:00 recovery -> /dev/block/mmcblk0p7
lrwxrwxrwx root     root              2011-01-01 04:00 resource -> /dev/block/mmcblk0p4
lrwxrwxrwx root     root              2011-01-01 04:00 system -> /dev/block/mmcblk0p11
lrwxrwxrwx root     root              2011-01-01 04:00 trust -> /dev/block/mmcblk0p2
lrwxrwxrwx root     root              2011-01-01 04:00 uboot -> /dev/block/mmcblk0p1
lrwxrwxrwx root     root              2011-01-01 04:00 userdata -> /dev/block/mmcblk0p15

### П4-1

$ adb shell getprop ro.product.model
R804

$ adb shell getprop ro.build.version.release
6.0.1

$ adb shell getprop ro.build.type
userdebug

$ adb shell getprop ro.hardware
rk30board

$ adb shell getprop ro.build.fingerprint
Android/rk3368/rk3368:6.0.1/MOB30J/user.root188.20200504.075001:userdebug/test-keys

### П4-2

$ adb shell getprop ro.boot.veritymode


$ adb shell getprop | grep -i verity

$ adb shell ls -l /dev/block/dm-*
/dev/block/dm-*: No such file or directory

$ adb shell "su 0 cat /proc/mounts" | grep -E " /system | /data | /cache "
/dev/block/platform/ff0f0000.rksdmmc/by-name/system /system ext4 ro,seclabel,noatime,nodiratime,noauto_da_alloc,data=ordered 0 0
/dev/block/platform/ff0f0000.rksdmmc/by-name/cache /cache ext4 rw,seclabel,nosuid,nodev,noatime,nodiratime,discard,noauto_da_alloc,data=ordered 0 0
/dev/block/platform/ff0f0000.rksdmmc/by-name/userdata /data ext4 rw,seclabel,nosuid,nodev,noatime,nodiratime,discard,noauto_da_alloc,errors=panic,data=ordered 0 0

$ adb shell ls -l /fstab* /verity_key
lrwxrwxrwx root     root              2011-01-01 04:00 fstab.rk30board -> /fstab.rk30board.bootmode.emmc
-rw-r--r-- root     root         2030 1969-12-31 16:00 fstab.rk30board.bootmode.emmc
-rw-r--r-- root     root         1992 1969-12-31 16:00 fstab.rk30board.bootmode.unknown
/verity_key: No such file or directory

$ adb shell "su 0 sh -c 'cat /fstab*'" | grep -vE '^#|^$'

/dev/block/platform/ff0f0000.rksdmmc/by-name/system         /system             ext4      ro,noatime,nodiratime,noauto_da_alloc                                  wait,resize,check
/dev/block/platform/ff0f0000.rksdmmc/by-name/cache          /cache              ext4      noatime,nodiratime,nosuid,nodev,noauto_da_alloc,discard                wait
/dev/block/platform/ff0f0000.rksdmmc/by-name/metadata       /metadata           ext4      noatime,nodiratime,nosuid,nodev,noauto_da_alloc,discard                wait,check
/dev/block/platform/ff0f0000.rksdmmc/by-name/userdata       /data               ext4      noatime,nodiratime,nosuid,nodev,noauto_da_alloc,discard,errors=panic   wait,check,encryptable=/metadata/key_file

/devices/ff0c0000.rksdmmc/mmc_host*         auto  auto    defaults        voldmanaged=sdcard1:auto,encryptable=userdata

/devices/ff580000.usb*     auto vfat defaults      voldmanaged=usb:auto
/devices/ff500000.usb*     auto vfat defaults      voldmanaged=usb:auto
/devices/ff540000.usb*     auto vfat defaults      voldmanaged=usb:auto
/devices/ff5c0000.usb*     auto vfat defaults      voldmanaged=usb:auto

/dev/block/zram0                                none                swap      defaults                                              zramsize=533413200

/dev/block/platform/ff0f0000.rksdmmc/by-name/system         /system             ext4      ro,noatime,nodiratime,noauto_da_alloc                                  wait,resize,check
/dev/block/platform/ff0f0000.rksdmmc/by-name/cache          /cache              ext4      noatime,nodiratime,nosuid,nodev,noauto_da_alloc,discard                wait
/dev/block/platform/ff0f0000.rksdmmc/by-name/metadata       /metadata           ext4      noatime,nodiratime,nosuid,nodev,noauto_da_alloc,discard                wait,check
/dev/block/platform/ff0f0000.rksdmmc/by-name/userdata       /data               ext4      noatime,nodiratime,nosuid,nodev,noauto_da_alloc,discard,errors=panic   wait,check,encryptable=/metadata/key_file

/devices/ff0c0000.rksdmmc/mmc_host*         auto  auto    defaults        voldmanaged=sdcard1:auto,encryptable=userdata

/devices/ff580000.usb*     auto vfat defaults      voldmanaged=usb:auto
/devices/ff500000.usb*     auto vfat defaults      voldmanaged=usb:auto
/devices/ff540000.usb*     auto vfat defaults      voldmanaged=usb:auto
/devices/ff5c0000.usb*     auto vfat defaults      voldmanaged=usb:auto

/dev/block/zram0                                none                swap      defaults                                              zramsize=533413200

/dev/block/rknand_system                   /system             ext4      ro,noatime,nodiratime,noauto_da_alloc,discard                                 wait,resize,check
/dev/block/rknand_cache                    /cache              ext4      noatime,nodiratime,nosuid,nodev,noauto_da_alloc,discard                       wait
/dev/block/rknand_metadata                 /metadata           ext4      noatime,nodiratime,nosuid,nodev,noauto_da_alloc,discard                       wait,check
/dev/block/rknand_userdata                 /data               ext4      noatime,nodiratime,nosuid,nodev,noauto_da_alloc,discard,errors=panic          wait,check,encryptable=/metadata/key_file

/devices/ff0c0000.rksdmmc/mmc_host/mmc*          auto       auto       defaults        voldmanaged=sdcard1:auto,encryptable=userdata

/devices/ff580000.usb*     auto vfat defaults      voldmanaged=usb:auto
/devices/ff500000.usb*     auto vfat defaults      voldmanaged=usb:auto
/devices/ff540000.usb*     auto vfat defaults      voldmanaged=usb:auto
/devices/ff5c0000.usb*     auto vfat defaults      voldmanaged=usb:auto

/dev/block/zram0                                none                swap      defaults                                              zramsize=533413200

$ adb shell "su 0 cat /proc/cmdline" | tr ' ' '\n' | grep -iE 'verity|selinux|hardware|veritykeyid'
androidboot.selinux=permissive
androidboot.hardware=rk30board

### П4-3

$ adb shell df /system /data
Filesystem               Size     Used     Free   Blksize
/system                  1.7G     1.2G   455.0M   4096
/data                    5.0G     2.8G     2.3G   4096

### П4-4

$ adb shell "su 0 sh -c 'ls -l /ueventd*.rc /init*.rc'"
-rw-r--r-- root     root         4587 1969-12-31 16:00 ueventd.rc
-rw-r--r-- root     root         8939 1969-12-31 16:00 ueventd.rk30board.rc
-rwxr-x--- root     root         5911 1969-12-31 16:00 init.connectivity.rc
-rwxr-x--- root     root          888 1969-12-31 16:00 init.environ.rc
-rwxr-x--- root     root        26661 1969-12-31 16:00 init.rc
-rwxr-x--- root     root          556 1969-12-31 16:00 init.rk30board.bootmode.emmc.rc
-rwxr-x--- root     root          453 1969-12-31 16:00 init.rk30board.bootmode.unknown.rc
-rwxr-x--- root     root           44 1969-12-31 16:00 init.rk30board.environment.rc
-rwxr-x--- root     root         7367 1969-12-31 16:00 init.rk30board.rc
-rwxr-x--- root     root         7151 1969-12-31 16:00 init.rk30board.usb.rc
-rwxr-x--- root     root         5385 1969-12-31 16:00 init.rockchip.rc
-rwxr-x--- root     root          160 1969-12-31 16:00 init.tablet.rc
-rwxr-x--- root     root         1921 1969-12-31 16:00 init.trace.rc
-rwxr-x--- root     root         9283 1969-12-31 16:00 init.usb.configfs.rc
-rwxr-x--- root     root         5339 1969-12-31 16:00 init.usb.rc
-rwxr-x--- root     root          342 1969-12-31 16:00 init.zygote32.rc

$ adb shell "su 0 sh -c 'grep -n ttyS /ueventd*.rc /init*.rc'"
/ueventd.rk30board.rc:47:#/dev/ttyS3                0600   gps        gps
/ueventd.rk30board.rc:52:#/dev/ttyS0                0660   bluetooth  net_bt_stack
/ueventd.rk30board.rc:53:/dev/ttyS2                0660   bluetooth  net_bt_stack
/ueventd.rk30board.rc:56:/dev/ttyS1                0777   system  system
/ueventd.rk30board.rc:57:/dev/ttyS3                0777   system  system
/ueventd.rk30board.rc:58:/dev/ttyS4                0777   system  system
/init.connectivity.rc:56:    chmod 0660 /dev/ttyS0
/init.connectivity.rc:57:    #chmod 0660 /dev/ttyS1
/init.connectivity.rc:60:    #chown bluetooth net_bt_stack /dev/ttyS1
/init.connectivity.rc:61:    chown bluetooth net_bt_stack /dev/ttyS0

$ adb shell "su 0 sh -c 'grep -n -E \"^on |ttyS\" /init*.rc'"
/init.connectivity.rc:2:on early-init
/init.connectivity.rc:10:on init
/init.connectivity.rc:16:on boot
/init.connectivity.rc:56:    chmod 0660 /dev/ttyS0
/init.connectivity.rc:57:    #chmod 0660 /dev/ttyS1
/init.connectivity.rc:60:    #chown bluetooth net_bt_stack /dev/ttyS1
/init.connectivity.rc:61:    chown bluetooth net_bt_stack /dev/ttyS0
/init.environ.rc:2:on init
/init.rc:14:on early-init
/init.rc:23:on init
/init.rc:204:on property:sys.boot_from_charger_mode=1
/init.rc:209:on load_system_props_action
/init.rc:212:on load_persist_props_action
/init.rc:218:on firmware_mounts_complete
/init.rc:222:on late-init
/init.rc:244:on post-fs
/init.rc:284:on post-fs-data
/init.rc:403:on boot
/init.rc:495:on nonencrypted
/init.rc:499:on property:vold.decrypt=trigger_default_encryption
/init.rc:502:on property:vold.decrypt=trigger_encryption
/init.rc:506:on property:sys.init_log_level=*
/init.rc:509:on charger
/init.rc:512:on property:vold.decrypt=trigger_reset_main
/init.rc:515:on property:vold.decrypt=trigger_load_persist_props
/init.rc:520:on property:vold.decrypt=trigger_post_fs_data
/init.rc:523:on property:vold.decrypt=trigger_restart_min_framework
/init.rc:526:on property:vold.decrypt=trigger_restart_framework
/init.rc:530:on property:vold.decrypt=trigger_shutdown_framework
/init.rc:534:on property:sys.powerctl=*
/init.rc:540:on property:sys.sysctl.extra_free_kbytes=*
/init.rc:544:on property:sys.sysctl.tcp_def_init_rwnd=*
/init.rc:582:on property:ro.debuggable=1
/init.rc:593:on property:ro.kernel.qemu=1
/init.rc:746:on property:persist.logd.logpersistd=logcatd
/init.rk30board.bootmode.emmc.rc:1:on fs
/init.rk30board.bootmode.unknown.rc:1:on fs
/init.rk30board.environment.rc:1:on init
/init.rk30board.rc:7:on post-fs
/init.rk30board.rc:17:on post-fs-data
/init.rk30board.rc:35:on boot
/init.rk30board.rc:143:on property:sys.boot_completed=1
/init.rk30board.rc:149:on property:ro.boot.baseband=N/A
/init.rk30board.rc:154:on property:sys.serialno=*
/init.rk30board.usb.rc:1:on init
/init.rk30board.usb.rc:7:on boot
/init.rk30board.usb.rc:16:on fs
/init.rk30board.usb.rc:22:on property:sys.usb.config=adb
/init.rk30board.usb.rc:31:on property:sys.usb.config=mtp
/init.rk30board.usb.rc:39:on property:sys.usb.config=mtp,adb
/init.rk30board.usb.rc:48:on property:sys.usb.config=rndis
/init.rk30board.usb.rc:57:on property:sys.usb.config=rndis,adb
/init.rk30board.usb.rc:68:on property:sys.usb.config=midi
/init.rk30board.usb.rc:78:on property:sys.usb.config=midi,adb
/init.rk30board.usb.rc:87:on property:sys.usb.config=ptp
/init.rk30board.usb.rc:95:on property:sys.usb.config=ptp,adb
/init.rk30board.usb.rc:104:on property:sys.usb.config=mass_storage
/init.rk30board.usb.rc:112:on property:sys.usb.config=mass_storage,adb
/init.rk30board.usb.rc:121:on property:sys.usb.config=accessory
/init.rk30board.usb.rc:129:on property:sys.usb.config=accessory,adb
/init.rk30board.usb.rc:138:on property:sys.usb.config=acm
/init.rk30board.usb.rc:146:on property:sys.usb.config=acm,adb
/init.rk30board.usb.rc:155:on property:sys.usb.config=rndis,dm
/init.rockchip.rc:4:on init
/init.rockchip.rc:22:on post-fs
/init.rockchip.rc:26:on post-fs-data
/init.rockchip.rc:41:on boot
/init.rockchip.rc:121:on property:ro.factory.hasUMS=false
/init.rockchip.rc:124:on property:ro.factory.hasUMS=cdrom
/init.rockchip.rc:127:on property:ro.factory.hasUMS=true
/init.rockchip.rc:131:on property:ro.boot.charger.emmc=1
/init.rockchip.rc:137:on property:ro.boot.charger.emmc=0
/init.rockchip.rc:144:on charger
/init.rockchip.rc:158:on property:sys.gmali.performance=ui
/init.rockchip.rc:165:on property:sys.gmali.performance=video
/init.rockchip.rc:173:on property:ro.factory.tool=1     
/init.rockchip.rc:178:on property:ro.rk.btchip=broadcom.bplus
/init.trace.rc:3:on boot
/init.usb.configfs.rc:1:on property:sys.usb.config=none && property:sys.usb.configfs=1
/init.usb.configfs.rc:9:on property:sys.usb.config=adb && property:sys.usb.configfs=1
/init.usb.configfs.rc:12:on property:sys.usb.ffs.ready=1 && property:sys.usb.config=adb && property:sys.usb.configfs=1
/init.usb.configfs.rc:21:on property:sys.usb.config=mtp && property:sys.usb.configfs=1
/init.usb.configfs.rc:30:on property:sys.usb.config=mtp,adb && property:sys.usb.configfs=1
/init.usb.configfs.rc:33:on property:sys.usb.ffs.ready=1 && property:sys.usb.config=mtp,adb && property:sys.usb.configfs=1
/init.usb.configfs.rc:43:on property:sys.usb.config=ptp && property:sys.usb.configfs=1
/init.usb.configfs.rc:52:on property:sys.usb.config=ptp,adb && property:sys.usb.configfs=1
/init.usb.configfs.rc:55:on property:sys.usb.ffs.ready=1 && property:sys.usb.config=ptp,adb && property:sys.usb.configfs=1
/init.usb.configfs.rc:65:on property:sys.usb.config=accessory && property:sys.usb.configfs=1
/init.usb.configfs.rc:74:on property:sys.usb.config=accessory,adb && property:sys.usb.configfs=1
/init.usb.configfs.rc:77:on property:sys.usb.ffs.ready=1 && property:sys.usb.config=accessory,adb && property:sys.usb.configfs=1
/init.usb.configfs.rc:87:on property:sys.usb.config=audio_source && property:sys.usb.configfs=1
/init.usb.configfs.rc:96:on property:sys.usb.config=audio_source,adb && property:sys.usb.configfs=1
/init.usb.configfs.rc:99:on property:sys.usb.ffs.ready=1 && property:sys.usb.config=audio_source,adb && property:sys.usb.configfs=1
/init.usb.configfs.rc:109:on property:sys.usb.config=accessory,audio_source && property:sys.usb.configfs=1
/init.usb.configfs.rc:119:on property:sys.usb.config=accessory,audio_source,adb && property:sys.usb.configfs=1
/init.usb.configfs.rc:122:on property:sys.usb.ffs.ready=1 && property:sys.usb.config=accessory,audio_source,adb && property:sys.usb.configfs=1
/init.usb.configfs.rc:133:on property:sys.usb.config=midi && property:sys.usb.configfs=1
/init.usb.configfs.rc:142:on property:sys.usb.config=midi,adb && property:sys.usb.configfs=1
/init.usb.configfs.rc:145:on property:sys.usb.ffs.ready=1 && property:sys.usb.config=midi,adb && property:sys.usb.configfs=1
/init.usb.configfs.rc:155:on property:sys.usb.config=rndis && property:sys.usb.configfs=1
/init.usb.configfs.rc:164:on property:sys.usb.config=rndis,adb && property:sys.usb.configfs=1
/init.usb.configfs.rc:167:on property:sys.usb.ffs.ready=1 && property:sys.usb.config=rndis,adb && property:sys.usb.configfs=1
/init.usb.rc:6:on post-fs-data
/init.usb.rc:12:on boot
/init.usb.rc:16:on property:sys.usb.config=none && property:sys.usb.configfs=0
/init.usb.rc:25:on property:sys.usb.config=adb && property:sys.usb.configfs=0
/init.usb.rc:35:on property:sys.usb.config=accessory && property:sys.usb.configfs=0
/init.usb.rc:44:on property:sys.usb.config=accessory,adb && property:sys.usb.configfs=0
/init.usb.rc:54:on property:sys.usb.config=audio_source && property:sys.usb.configfs=0
/init.usb.rc:63:on property:sys.usb.config=audio_source,adb && property:sys.usb.configfs=0
/init.usb.rc:73:on property:sys.usb.config=accessory,audio_source && property:sys.usb.configfs=0
/init.usb.rc:82:on property:sys.usb.config=accessory,audio_source,adb && property:sys.usb.configfs=0
/init.usb.rc:93:on property:persist.sys.usb.config=*
/init.usb.rc:101:on property:sys.usb.typec.mode=dfp
/init.usb.rc:105:on property:sys.usb.typec.mode=ufp
/init.usb.rc:110:on property:sys.usb.typec.data_role=device
/init.usb.rc:114:on property:sys.usb.typec.data_role=host
/init.usb.rc:119:on property:sys.usb.typec.power_role=source
/init.usb.rc:123:on property:sys.usb.typec.power_role=sink

$ adb shell "su 0 sh -c 'grep -rn ttyS /system/etc/*.sh /system/bin/*.sh 2>/dev/null'"

$ adb shell ls -lZ /dev/ttyS3
crwxrwxrwx system   system            u:object_r:serial_device:s0 ttyS3

$ adb shell ls -l /dev/ttyS3
crwxrwxrwx system   system     4,  67 2026-12-27 02:17 ttyS3

### П4-5

$ adb shell "su 0 sh -c 'grep -n -A3 flash_recovery /init*.rc'"
/init.rc:691:service flash_recovery /system/bin/install-recovery.sh
/init.rc-692-    class main
/init.rc-693-    oneshot
/init.rc-694-

$ adb shell "su 0 ls -lZ /system/bin/install-recovery.sh /system/etc/install-recovery.sh"
/system/bin/install-recovery.sh: No such file or directory
/system/etc/install-recovery.sh: No such file or directory

$ adb shell "su 0 cat /system/bin/install-recovery.sh" | head -40
cat: /system/bin/install-recovery.sh: No such file or directory

### П4-6

$ adb exec-out "su 0 dd if=/dev/block/platform/ff0f0000.rksdmmc/by-name/boot bs=16 count=1 2>/dev/null" | xxd
00000000: 4b52 4e4c 6cbc 1b00 1f8b 0800 0000 0000  KRNLl...........

$ adb exec-out "su 0 dd if=/dev/block/platform/ff0f0000.rksdmmc/by-name/kernel bs=16 count=1 2>/dev/null" | xxd
00000000: 4b52 4e4c 70cc cb00 1000 0014 0000 0000  KRNLp...........

### П4-7
p5: 73728 32768 
p6: 106496 65536 
p7: 172032 65536 
p11: 737280 3563520 

### П4-8

$ adb shell "toybox 2>/dev/null | tr ' ' '\n' | grep -xE 'md5sum|sha1sum|sha256sum|stat|chown|cp'"
chown
cp
md5sum
sha1sum
stat

$ adb shell "toybox | cat"
acpi base64 basename blkid blockdev bzcat cal cat chattr chcon chgrp
chmod chown chroot cksum clear cmp comm cp cpio cut date dd df dirname
dmesg dos2unix du echo egrep env expand expr fallocate false fgrep
find free freeramdisk fsfreeze getenforce getprop grep groups head
help hostname hwclock id ifconfig inotifyd insmod install kill killall
ln load_policy logname losetup ls lsattr lsmod lsusb makedevs md5sum
mkdir mkfifo mknod mkswap mktemp modinfo more mount mountpoint mv
nbd-client nc netcat netstat nice nl nohup od partprobe paste patch
pgrep pidof pivot_root pkill pmap printenv printf pwd pwdx readlink
realpath renice restorecon rev rfkill rm rmdir rmmod route runcon
sed seq setenforce setprop setsid sha1sum sleep sort split stat strings
swapoff swapon switch_root sync sysctl tac tail tar taskset tee time
timeout top touch tr traceroute traceroute6 true truncate tty umount
uname uniq unix2dos usleep vconfig vmstat wc which whoami xargs yes


$ adb shell ls -l /system/bin/restorecon /system/bin/log /system/bin/toybox /system/bin/toolbox
lrwxr-xr-x root     shell             2020-05-03 15:54 restorecon -> toybox
lrwxr-xr-x root     shell             2020-05-03 15:54 log -> toolbox
-rwxr-xr-x root     shell      310888 2020-05-03 15:54 toybox
-rwxr-xr-x root     shell      148272 2020-05-03 15:54 toolbox

### П4-10

$ adb shell dumpsys package io.github.lakie.treadmill | grep -E 'userId=|codePath=|versionCode|flags=|OTA_SIGNAL|TREADMILL_ADMIN'
  Permission [io.github.lakie.treadmill.permission.TREADMILL_ADMIN] (f7c4c4a):
    perm=Permission{437cd41 io.github.lakie.treadmill.permission.TREADMILL_ADMIN}
    userId=10071
    codePath=/data/app/io.github.lakie.treadmill-2
    versionCode=1084 targetSdk=23
    flags=[ HAS_CODE ALLOW_CLEAR_USER_DATA ]
      io.github.lakie.treadmill.permission.TREADMILL_ADMIN: prot=signature, INSTALLED
      io.github.lakie.treadmill.updater.permission.OTA_SIGNAL
      io.github.lakie.treadmill.updater.permission.OTA_SIGNAL: granted=true

$ adb shell dumpsys package io.github.lakie.treadmill.updater | grep -E 'userId=|codePath=|versionCode|flags=|OTA_SIGNAL|TREADMILL_ADMIN'
  Permission [io.github.lakie.treadmill.updater.permission.OTA_SIGNAL] (93f05bc):
    perm=Permission{4185168 io.github.lakie.treadmill.updater.permission.OTA_SIGNAL}
    userId=10064
    codePath=/data/app/io.github.lakie.treadmill.updater-2
    versionCode=1084 targetSdk=23
    flags=[ HAS_CODE ALLOW_CLEAR_USER_DATA ]
      io.github.lakie.treadmill.updater.permission.OTA_SIGNAL: prot=signature, INSTALLED
      io.github.lakie.treadmill.permission.TREADMILL_ADMIN
      io.github.lakie.treadmill.permission.TREADMILL_ADMIN: granted=true

$ adb shell "su 0 grep treadmill /data/system/packages.list"
io.github.lakie.treadmill.updater 10064 0 /data/data/io.github.lakie.treadmill.updater default 3003
io.github.lakie.treadmill 10071 0 /data/data/io.github.lakie.treadmill default 3003

### П4-11

$ unzip -v treadmill-updater.apk | grep '\.so'
    6032  Stored     6032   0% 01-01-1981 01:01 3784dced  lib/armeabi-v7a/libtreadmill_serial.so

### П4-12

$ adb shell ls -lZ /system/priv-app | head -40
drwxr-xr-x root     root              u:object_r:system_file:s0 BackupRestoreConfirmation
drwxr-xr-x root     root              u:object_r:system_file:s0 ConfigUpdater
drwxr-xr-x root     root              u:object_r:system_file:s0 ContactsProvider
drwxr-xr-x root     root              u:object_r:system_file:s0 DefaultContainerService
drwxr-xr-x root     root              u:object_r:system_file:s0 DownloadProvider
drwxr-xr-x root     root              u:object_r:system_file:s0 ExternalStorageProvider
drwxr-xr-x root     root              u:object_r:system_file:s0 FusedLocation
drwxr-xr-x root     root              u:object_r:system_file:s0 GmsCore
drwxr-xr-x root     root              u:object_r:system_file:s0 GoogleBackupTransport
drwxr-xr-x root     root              u:object_r:system_file:s0 GoogleFeedback
drwxr-xr-x root     root              u:object_r:system_file:s0 GoogleLoginService
drwxr-xr-x root     root              u:object_r:system_file:s0 GooglePackageInstaller
drwxr-xr-x root     root              u:object_r:system_file:s0 GooglePartnerSetup
drwxr-xr-x root     root              u:object_r:system_file:s0 GoogleServicesFramework
drwxr-xr-x root     root              u:object_r:system_file:s0 InputDevices
drwxr-xr-x root     root              u:object_r:system_file:s0 Launcher3
drwxr-xr-x root     root              u:object_r:system_file:s0 ManagedProvisioning
drwxr-xr-x root     root              u:object_r:system_file:s0 MediaProvider
drwxr-xr-x root     root              u:object_r:system_file:s0 MusicFX
drwxr-xr-x root     root              u:object_r:system_file:s0 OneTimeInitializer
drwxr-xr-x root     root              u:object_r:system_file:s0 Phonesky
drwxr-xr-x root     root              u:object_r:system_file:s0 ProxyHandler
drwxr-xr-x root     root              u:object_r:system_file:s0 Settings
drwxr-xr-x root     root              u:object_r:system_file:s0 SettingsProvider
drwxr-xr-x root     root              u:object_r:system_file:s0 SharedStorageBackup
drwxr-xr-x root     root              u:object_r:system_file:s0 Shell
drwxr-xr-x root     root              u:object_r:system_file:s0 StatementService
drwxr-xr-x root     root              u:object_r:system_file:s0 StressTest
drwxr-xr-x root     root              u:object_r:system_file:s0 SystemUI
drwxr-xr-x root     root              u:object_r:system_file:s0 TelephonyProvider
drwxr-xr-x root     root              u:object_r:system_file:s0 Velvet
drwxr-xr-x root     root              u:object_r:system_file:s0 VpnDialogs
drwxr-xr-x root     root              u:object_r:system_file:s0 WallpaperCropper

$ adb shell getenforce
Permissive

### П4-13

$ adb shell settings get secure install_non_market_apps
1

### П4-14

$ adb shell ls -l /system/xbin/su
-rwsr-sr-x root     root        10176 2020-05-03 15:54 su

$ adb shell "su 0 strings /system/xbin/su" | grep -iE "not allowed|usage|uid" | head
setuid
getpwuid
getuid
invalid uid/gid '%s'
not allowed
usage: su [UID[,GID[,GID2]...]] [COMMAND [ARG...]]
setuid failed

### П4-15

$ keytool -printcert -jarfile fw-res.apk | grep -E 'Owner|SHA256'
Owner: EMAILADDRESS=android@android.com, CN=Android, OU=Android, O=Android, L=Mountain View, ST=California, C=US
	 SHA256: 2D:37:0C:21:F5:DF:D5:53:D2:A7:96:31:4B:70:92:5F:B3:8A:DE:EF:90:86:4C:92:0B:BB:BB:12:88:7D:35:22
Signature algorithm name: SHA256withRSA

### П4-9

$ adb shell "su 0 md5sum /dev/block/platform/ff0f0000.rksdmmc/by-name/boot /dev/block/platform/ff0f0000.rksdmmc/by-name/system"
557a00561722cad25f0750e9db13b8f1  /dev/block/platform/ff0f0000.rksdmmc/by-name/boot
48bf489fcde54e78887fdf1342ca66ab  /dev/block/platform/ff0f0000.rksdmmc/by-name/system

```

## П4-9 і П4-16

27.12.2026, застосунок і агент 1084. На флеш нічого не записано, root не змінювали, до доріжки нічого не підключено.

**Висновки:**

1. **Loader за LBA 106496 віддав не `boot`.** Android за тим самим номером бачить `KRNL`, як у бекапі, а `rkdeveloptool rl 106496 64` повернув 32 КБ нулів. Доки причину не з'ясовано, `wl 106496 …` і `wl 737280 …` з розділу 7 процедури (рівень 3) виконувати не можна: запис може потрапити не в той розділ. Відкат через Loader **не підтверджено**. **Доповнення:** причину знайдено, це зсув на 8192 сектори, див. «Адресація Loader».
2. **md5 усього `system` не годиться як критерій відкату.** Він змінюється за одне звичайне перезавантаження, хоча файли ті самі. md5 `boot` стабільний.
3. **Консоль після перезавантаження сама не відкривається.** Android показує вибір домашнього екрана (Launcher3 або Treadmil). `:link` і агент стартують самі.

### П4-9: перезавантаження

| Перевірка | До | Після | Результат |
|---|---|---|---|
| md5 `boot` | `557a00561722cad25f0750e9db13b8f1` | той самий | збіг |
| md5 `system` | `48bf489fcde54e78887fdf1342ca66ab` | `2a8e7c83bda25514cdb9fb298c582fb2` | **різниться** |
| `:link` | працює | стартував сам через `BootReceiver`, `лінк відкрито (EMULATOR)` | так |
| Агент оновлень | працює | стартував сам | так |
| Консоль як HOME | — | вибір домашнього екрана, типового не задано; нічого не вибрано | **ні** |
| Буфер збоїв | — | порожній | так |

`boot_id` змінився, `sys.boot_completed` = 1 через 31 с.

Розділ `system` побайтово порівняно з бекапом (md5 цієї частини бекапу `df687e35ca593f27089f2c41b8f62de7`). Різняться 8 байтів, усі в суперблоці ext4 (байти 1024–2047):

| Поле | Бекап | Після перезавантаження |
|---|---|---|
| час монтування і час запису | — | змінено, 6 байтів |
| лічильник монтувань | 184 | 187 |
| `kbytes_written` | 281056 | 281080 |

Узгоджується з dmesg: `resize2fs` («Nothing to do»), коротке монтування, `e2fsck` («clean»), потім монтування ro. Для перевірки відкату порівнюйте розділ без байтів 1024–2047 або файли окремо.

### П4-16: Loader

`rkdeveloptool` 1.32 зібрано на Mac з `rockchip-linux/rkdeveloptool`, коміт `304f073752fd25c854e1bcf05d8e7f925b1f4e14`. У Loader планшет входить через `adb reboot loader`, кнопка `UPD` не потрібна.

| Команда | Спроба 1 | Спроба 2 |
|---|---|---|
| `ld` | `Vid=0x2207,Pid=0x330a … Loader` | те саме |
| `rfi` | SAMSUNG, 7456 MB, 15269888 секторів | не запускали |
| `rci` | `41 30 33 33 0 0 0 0 0 0 0 0 30 30 31 56` | не запускали |
| `rcb` | `Read capability Fail!` | не запускали |
| `rl 106496 64` | зависла, 0 байтів | 100 %, 32768 байтів, **самі нулі** |
| `rd` | зависла, вихід вимкненням живлення | `Reset Device OK.` |

Зависання почалося одразу після `rcb`; без `rcb` його не було. Імовірно, невдала `rcb` збиває обмін по USB, але це одна спроба на кожен варіант. `rcb` краще не використовувати.

Порівняння 64 секторів з LBA 106496:

| Джерело | md5 | Початок |
|---|---|---|
| Повний бекап | `1c6020598748821e1c2188c601a719d4` | `KRNL` |
| Android, `dd if=/dev/block/mmcblk0 skip=106496` після Loader | `1c6020598748821e1c2188c601a719d4` | `KRNL` |
| Loader, `rl 106496 64` | `bb7df04e1b0a2570657527a7e108ae23` | нулі |

Два можливі пояснення, жодне не доведено:

- **Loader додає зсув 0x2000 (8192) секторів.** Тоді він читав LBA 114688, де в бекапі справді нулі. Але нулі є і в багатьох інших місцях, тож збіг мало що доводить.
- **Loader повертає нулі замість даних** незалежно від адреси.

Розрізнити їх можна одним читанням: `rl 98304 64`. Якщо зсув 8192 є, вийде `KRNL` з md5 `1c602059…19d4`. Якщо знову нулі, потрібна ділянка, де в бекапі точно не нулі. Ці читання не входили в дозволений перелік, тому їх **не робили**.

### Стан планшета після перевірок

Після вимкнення живлення і після `rd` Android завантажився, md5 `boot` збігається з еталоном, `:link` і агент стартували самі, буфер збоїв порожній. Після холодного старту `:link` з'явився приблизно на 52-й секунді, після `rd` і звичайного перезавантаження раніше. На екрані вибір домашнього екрана. md5 `system` після Loader не перераховували.

## Адресація Loader

27.12.2026, лише читання (`ld`, `rl`, `rd`), з дозволу замовника. `rcb` не запускали, зависань не було.

**Висновок: для читання LBA у Loader = LBA в Android − 8192.** Підтверджено у двох точках. Запис через Loader **не перевіряли**.

| Розділ | LBA в Android і в бекапі | LBA у Loader | Результат `rl … 64` |
|---|---|---|---|
| `boot` | 106496 | 98304 | md5 `1c6020598748821e1c2188c601a719d4`, починається з `KRNL`: **повний збіг** з бекапом |
| `system` | 737280 | 729088 | md5 `9da5e274077dc95a59831e16415b1754`, у бекапі `b507a872f78a59c2544c327c478e8f33`: різняться 9 байтів, **усі в суперблоці** |

Байти `system`, що різняться (`cmp -l`, відлік з 1; значення вісімкові: Loader, бекап):

```text
1069 146 174
1070 130  12
1071  61  60
1073 146 174
1074 130  12
1075  61  60
1077 275 270
1401  10 340
1402 112 111
```

Це час монтування і запису, лічильник монтувань (184 → 189) і `kbytes_written`. Поза байтами 1024–2047 різниці немає.

Нулі з `rl 106496` пояснено: Loader читав LBA 114688, де в бекапі нулі.

### Що це означає для відкату

- `wl 106496` і `wl 737280` залишаються **забороненими**. За тим самим зсувом вони потрапили б на 8192 сектори (4 МБ) далі, всередину того ж розділу, і зіпсували б його.
- Адреси-кандидати для запису: `boot` 98304, `system` 729088. Чи має `wl` той самий зсув, що й `rl`, **не доведено**: це можна перевірити лише записом.
- `wl 0` з повним образом **не виконувати**: за тим самим зсувом весь образ ліг би на 4 МБ далі. Перші 8192 сектори з такою адресацією, ймовірно, недоступні.

### Стан планшета

Після `rd` (`Reset Device OK.`) Android завантажився через 28 с. md5 `boot` збігається з еталоном, `/system` змонтовано ro, `:link` і агент стартували самі, буфер збоїв порожній. На екрані був вибір домашнього екрана. Консоль запущено через `am start`, вона відкрилася; типовий домашній екран не змінювали.
