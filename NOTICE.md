# Third-party notices

## libgphoto2

The Canon EOS operation and property codes used by this project, and the value tables in
`app/src/main/java/app/canonlv/canon/EosValues.kt` (ISO, shutter speed, aperture) and the battery
level steps, were taken from [libgphoto2](https://github.com/gphoto/libgphoto2)
(`camlibs/ptp2/ptp.h`, `ptp.c`, `config.c`), which is licensed under the GNU LGPL v2.1 or later.
No libgphoto2 source code is included or linked; only protocol constants and lookup data were
transcribed. If you reuse `EosValues.kt` elsewhere, check libgphoto2's license for your case.

## Trademarks

"Canon" and "EOS" are trademarks of Canon Inc. This project is not affiliated with Canon.
