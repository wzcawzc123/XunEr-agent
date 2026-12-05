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
                    "用户明确要求看图（给我看／发我／展示／让我看看）时**必须**置 show_to_user=true，" +
                    "会在对话中生成可点开大图、保存的展示卡片；只有你自己检查、比对、中间步骤时才用默认的 false。",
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
                                        "是否在对话中向用户展示这张图（默认 false 不展示；" +
                                            "仅最终结果图或用户要看的图才置 true）",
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
                    "同一轮最多调用 2 次本工具（即最多 12 张）。" +
                    "show_to_user=true 时多张图会在对话里合成一个可翻页的牌堆卡片；" +
                    "用户明确要求看图时**必须**传 true，只有调试、比对、中间检查等自己用的场景才用默认的 false。" +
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
                                        "是否在对话中向用户展示这些图（默认 false 不展示；" +
                                            "仅最终结果图或用户要看的图才置 true，多张图合成一个可翻页的牌堆卡片）",
                                    ),
                            ),
                    )
                    .put("required", JSONArray(listOf("paths"))),
            ),
        )
    }
}
