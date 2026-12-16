package com.zmf.agent.capability.tools.browser.support

/**
 * 浏览数据工具的参数解析：把 `kinds` 字符串拆分为清除项清单。
 *
 * 逗号（半角与全角）、顿号、空格都算分隔符；空项丢弃；结果为空表示调用方取缺省（全部）。
 */
internal fun parseKindsArg(raw: String?): List<String> =
    raw?.split(',', '，', '、', ' ')
        ?.map { it.trim().lowercase() }
        ?.filter { it.isNotEmpty() }
        .orEmpty()
