package io.github.mangi.eta.agent.model.catalog

import org.json.JSONArray
import org.json.JSONObject

/** 文件路径到模型视觉输入的通用能力，不依赖任何个人数据 Provider。 */
internal object AgentFileVisionToolCatalog {
    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = "read_image",
                description = "读取用户指定路径或系统相册 URI 中的一张图片，并作为视觉输入提供给模型。" +
                    "同一轮最多调用 3 张；并行调用时各自独立返回，模型可一次观察多张图片后再继续。" +
                    "每次调用必须显式声明 visibility：" +
                    "result = 这张图本身就是给用户看的结果（用户要求看图，或这是最终交付的成品），" +
                    "会在对话里生成可点开大图、保存的图片卡片；" +
                    "debug = 你自己检查、比对、调试用的中间图，折叠进工作过程（用户展开仍能看到真图），不会刷屏。" +
                    "visibility 只决定图放在哪里给用户看，不影响你收到的视觉输入。",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "path",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 1_024)
                                    .put("description", "任意绝对图片路径、file URI 或系统相册 content URI；本机路径由 Root 读取"),
                            )
                            .put(
                                "visibility",
                                visibilitySchema(
                                    "result：给用户看的结果卡片；debug：自己检查用、折叠在工作过程里（用户展开可见）。必填。",
                                ),
                            ),
                    )
                    .put("required", JSONArray(listOf("path", "visibility"))),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = "read_images",
                description = "一次读取多张图片作为视觉输入，按 paths 顺序全部交给模型。" +
                    "同一轮最多调用 2 次本工具（即最多 12 张）。" +
                    "visibility 语义与 read_image 相同，作用于整批：" +
                    "result 时多张图在对话里合成一个可翻页的牌堆卡片；" +
                    "debug 时整批折叠进工作过程（展开仍是真图）。" +
                    "同一轮里外露的结果卡片过多时，多出来的会自动折叠进工作过程（展开仍可见），" +
                    "所以不要为了规避这一点而拆成多次调用。" +
                    "部分图片读取失败时其余照常返回，失败原因在结果里逐张注明。",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "paths",
                                JSONObject()
                                    .put("type", "array")
                                    .put("maxItems", 6)
                                    .put(
                                        "items",
                                        JSONObject()
                                            .put("type", "string")
                                            .put("maxLength", 1_024)
                                            .put("description", "任意绝对图片路径、file URI 或系统相册 content URI；本机路径由 Root 读取"),
                                    )
                                    .put("description", "要读取的图片路径列表（1~6 项，顺序即返回顺序）"),
                            )
                            .put(
                                "visibility",
                                visibilitySchema(
                                    "result：给用户看的结果卡片，多张合成一个牌堆；" +
                                        "debug：自己检查用、整批折叠在工作过程里（展开可见）。必填。",
                                ),
                            ),
                    )
                    .put("required", JSONArray(listOf("paths", "visibility"))),
            ),
        )
    }

    /**
     * visibility 参数定义。
     *
     * 用 enum 而不是 boolean：boolean 只有「发 / 不发」两个状态，模型无法表达
     * 「这是结果，但此刻不必打扰用户」，也只能靠猜默认值；枚举把默认选择变成必答题，
     * 且非法值会被 [io.github.mangi.eta.agent.model.AgentToolCallValidator] 的 enum 校验挡下，
     * 报错信息里直接列出合法取值。
     */
    private fun visibilitySchema(description: String): JSONObject = JSONObject()
        .put("type", "string")
        .put("enum", JSONArray(listOf("result", "debug")))
        .put("description", description)
}
