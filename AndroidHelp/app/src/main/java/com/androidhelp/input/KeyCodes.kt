package com.androidhelp.input

/** 远程按键别名 → Android KeyEvent 名称/数字映射。 */
object KeyCodes {
    private val ALIASES: Map<String, String> = mapOf(
        "back" to "KEYCODE_BACK",
        "home" to "KEYCODE_HOME",
        "recents" to "KEYCODE_APP_SWITCH",
        "power" to "KEYCODE_POWER",
        "volume_up" to "KEYCODE_VOLUME_UP",
        "volume_down" to "KEYCODE_VOLUME_DOWN",
        "mute" to "KEYCODE_VOLUME_MUTE",
        "wakeup" to "KEYCODE_WAKEUP",
        "sleep" to "KEYCODE_SLEEP",
        "enter" to "KEYCODE_ENTER",
        "menu" to "KEYCODE_MENU",
        "tab" to "KEYCODE_TAB",
        "backspace" to "KEYCODE_DEL",
        "delete" to "KEYCODE_FORWARD_DEL",
        "search" to "KEYCODE_SEARCH",
        "camera" to "KEYCODE_CAMERA",
        "dpad_up" to "KEYCODE_DPAD_UP",
        "dpad_down" to "KEYCODE_DPAD_DOWN",
        "dpad_left" to "KEYCODE_DPAD_LEFT",
        "dpad_right" to "KEYCODE_DPAD_RIGHT",
        "dpad_center" to "KEYCODE_DPAD_CENTER",
        "media_play_pause" to "KEYCODE_MEDIA_PLAY_PAUSE",
        "media_next" to "KEYCODE_MEDIA_NEXT",
        "media_previous" to "KEYCODE_MEDIA_PREVIOUS",
    )

    private val KEYCODE_NAME = Regex("^KEYCODE_[A-Z0-9_]+$")

    /**
     * 把协议里的 key 字段解析成 `input keyevent` 的参数：
     *  - 别名（back / home / sleep / wakeup ...）→ KEYCODE_XXX
     *  - 已经是 KEYCODE_XXX 形式 → 原样（大写）
     *  - 0~1000 的数字 → 原样数字
     * 其他返回 null（调用方返回 E_BAD_REQUEST）。
     */
    fun resolve(key: String): String? {
        val k = key.trim().lowercase()
        if (k.isEmpty()) return null
        ALIASES[k]?.let { return it }
        val upper = k.uppercase()
        if (KEYCODE_NAME.matches(upper)) return upper
        val number = k.toIntOrNull()
        if (number != null && number in 0..1000) return number.toString()
        return null
    }

    fun aliasList(): List<String> = ALIASES.keys.sorted()
}