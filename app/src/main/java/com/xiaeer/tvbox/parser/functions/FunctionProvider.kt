package com.xiaeer.tvbox.parser.functions

/**
 * 内置函数提供者接口
 *
 * 每个函数文件实现此接口，向 FunctionRegistry 注册自己的函数。
 * 通用函数放 CommonFunctions，网站专用函数放 sites/xxx/ 目录。
 */
interface FunctionProvider {

    /**
     * 返回函数名到函数实现的映射
     * key = 函数名（如 "md5"），value = 函数实现（接收参数列表，返回字符串结果）
     */
    fun getFunctions(): Map<String, (List<String>) -> String>
}
