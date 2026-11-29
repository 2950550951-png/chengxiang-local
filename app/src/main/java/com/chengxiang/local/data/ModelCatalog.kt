package com.chengxiang.local.data

/**
 * A real NCNN model, not a parameter preset. Each entry has its own weights,
 * native scale and input/output blob names.
 */
data class ModelSpec(
    val id: String,
    val label: String,
    val domain: String,
    val note: String,
    val nativeScale: Int,
    val inputName: String,
    val outputName: String,
    val paramUrl: String?,
    val binUrl: String?,
    val sizeMb: Int,
    val paramBytes: Long = 0,
    val binBytes: Long = 0,
    val usesCuganPack: Boolean = false,
    val preferDenoise: Boolean = false,
    val sharpen: Float = 20f,
    val denoise: Float = 16f,
    val detail: Float = 26f,
)

object ModelCatalog {
    private const val ESR = "https://raw.githubusercontent.com/genie-design/ESRGAN-ncnn-models/main"
    val models = listOf(
        ModelSpec(
            "cugan", "动漫 · Real-CUGAN", "anime",
            "二次元/线条专用，2x/3x/4x 可选，保留线条", 2, "in0", "out0",
            null, null, 46, usesCuganPack = true, preferDenoise = true,
            sharpen = 16f, denoise = 22f, detail = 24f,
        ),
        ModelSpec(
            "esrgan", "实拍/电影 · Real-ESRGAN", "photo",
            "真实照片、电影、人像通用；4x 权重，非人像专用", 4, "data", "output",
            "$ESR/realesrgan-x4plus/realesrgan-x4plus.param",
            "$ESR/realesrgan-x4plus/realesrgan-x4plus.bin",
            32, 116029, 33424520, sharpen = 18f, denoise = 14f, detail = 22f,
        ),
        ModelSpec(
            "esrgan_anime", "动漫 · Real-ESRGAN Anime", "anime",
            "Real-ESRGAN 动漫权重，线条更干净", 4, "data", "output",
            "$ESR/realesrgan-x4plus-anime/realesrgan-x4plus-anime.param",
            "$ESR/realesrgan-x4plus-anime/realesrgan-x4plus-anime.bin",
            9, 30290, 8943500, sharpen = 14f, denoise = 18f, detail = 20f,
        ),
        ModelSpec(
            "animevideo", "动漫视频 · AnimeVideo v3", "anime-video",
            "逐帧动漫视频权重，2x，体积小、速度快", 2, "data", "output",
            "$ESR/realesr-animevideov3-x2/realesr-animevideov3-x2.param",
            "$ESR/realesr-animevideov3-x2/realesr-animevideov3-x2.bin",
            2, 3173, 1247368, sharpen = 12f, denoise = 14f, detail = 18f,
        ),
        ModelSpec(
            "nmkd", "实拍/电影 · NMKD Superscale", "photo",
            "NMKD 通用照片权重，4x，细节偏自然", 4, "data", "output",
            "$ESR/4x_NMKD-Superscale-SP_178000_G/4x_NMKD-Superscale-SP_178000_G.param",
            "$ESR/4x_NMKD-Superscale-SP_178000_G/4x_NMKD-Superscale-SP_178000_G.bin",
            32, 166580, 33424520, sharpen = 16f, denoise = 18f, detail = 22f,
        ),
    )
}
