package com.retweakeverything.osmoremote.ui

/** Public pages the app points to. */
object Links {
    const val REPO = "https://github.com/DaFr0n/osmo-action-remote"
    /** How to flash and use the ESP32 relay. */
    const val ESP32_GUIDE = "$REPO/tree/main/firmware#flashing"
    /** Where to get the relay images. The app needs the firmware from this repository: older ones lack the battery mode. */
    const val FIRMWARE = "$REPO/tree/main/firmware#get-the-firmware"
}
