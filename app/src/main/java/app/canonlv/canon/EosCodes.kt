package app.canonlv.canon

/** Values verified against libgphoto2 camlibs/ptp2/ptp.h and config.c. */
object Eos {
    const val OP_SET_DEVICE_PROP_VALUE_EX = 0x9110
    const val OP_SET_REMOTE_MODE = 0x9114
    const val OP_SET_EVENT_MODE = 0x9115
    const val OP_GET_EVENT = 0x9116
    const val OP_KEEP_DEVICE_ON = 0x911D
    const val OP_GET_VIEWFINDER_DATA = 0x9153 // param 0x00200000 ("from trace")
    const val OP_DO_AF = 0x9154
    const val OP_ZOOM = 0x9158
    const val OP_ZOOM_POSITION = 0x9159
    const val OP_AF_CANCEL = 0x9160

    const val PROP_EVF_OUTPUT_DEVICE = 0xD1B0 // bitmask: 1 TFT, 2 PC, 4 MOBILE, 8 MOBILE2
    const val PROP_EVF_MODE = 0xD1B1

    const val OUT_TFT = 1
    const val OUT_PC = 2

    const val RC_NOT_READY = 0xA102 // viewfinder frame not there yet
    const val RC_DEVICE_BUSY = 0x2019

    const val LV_JPEG_A = 1
    const val LV_JPEG_B = 9 // movie mode
    const val LV_JPEG_C = 11
    const val LV_HISTOGRAM = 17
}
