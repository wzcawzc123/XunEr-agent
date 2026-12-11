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
                    "可并行调用多张，各自独立返回，模型可一次观察多张图片后再继续。" +
                    "单轮累计受图片预算限制，超出部分会被截断并在结果中逐张列出。" +
                    "需要一次对比或交付多张时改用 read_images。" +
                    "show_to_user 决定这张图要不要给用户看：" +
                    "true 外露成可点开、可保存的图片卡片；false 只你自己看，不进对话。",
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
                                "show_to_user",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put(
                                        "description",
                                        "true = 外露成图片卡片给用户看；false 或不传 = 只你自己看",
                                    ),
                            ),
                    )
                    .put("required", JSONArray(listOf("path"))),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = "read_images",
                description = "一次读取多张图片作为视觉输入，按 paths 顺序全部交给模型。" +
                    "只需顺序查找、看完一两张就能决定时改用 read_image 逐张读。" +
                    "单次最多 6 张；多次调用累计受图片预算限制，超出会截断并在结果中逐张列出。" +
                    "show_to_user 作用于整批：true 时多张图合成一个可翻页的牌堆卡片；false 只你自己看。" +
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
                                "show_to_user",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put(
                                        "description",
                                        "true = 外露成图片卡片给用户看（多张合成一个可翻页牌堆）；false 或不传 = 只你自己看",
                                    ),
                            ),
                    )
                    .put("required", JSONArray(listOf("paths"))),
            ),
        )
    }
}
