package com.chengxiang.local.ui

import android.Manifest
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material3.*
import androidx.compose.material3.Switch
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.chengxiang.local.BuildConfig
import com.chengxiang.local.data.MediaExporter
import com.chengxiang.local.data.ModelCatalog
import com.chengxiang.local.data.ModelRepository
import com.chengxiang.local.data.RifeRepository
import com.chengxiang.local.engine.LocalEngine
import com.chengxiang.local.engine.NcnnEngine
import com.chengxiang.local.engine.RifeEngine
import com.chengxiang.local.engine.VideoProcessor
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

private val Amber = Color(0xFFE5B574)
private val Ink = Color(0xFF080B0F)
private val Surface = Color(0xFF11171F)
private val Ivory = Color(0xFFF2EDE3)
private val Muted = Color(0xFF8A929D)


@Composable
fun ChengXiangScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val engine = remember { LocalEngine(context) }
    var mediaType by remember { mutableStateOf("image") }
    var mode by remember { mutableStateOf("A") }
    var uri by remember { mutableStateOf<Uri?>(null) }
    var videoUri by remember { mutableStateOf<Uri?>(null) }
    var split by remember { mutableFloatStateOf(0.5f) }
    var output by remember { mutableStateOf<File?>(null) }
    var outputUri by remember { mutableStateOf<Uri?>(null) }
    var running by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf(false) }
    var downloadPct by remember { mutableIntStateOf(0) }
    var downloadRead by remember { mutableLongStateOf(0L) }
    var downloadTotal by remember { mutableLongStateOf(0L) }
    var modelTick by remember { mutableIntStateOf(0) }
    var progress by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf("从相册选择照片开始") }
    var lastReport by remember { mutableStateOf("") }
    var rifeEnabled by remember { mutableStateOf(false) }
    var cpuSafe by remember { mutableStateOf(true) }
    var gpuSafe by remember { mutableStateOf(true) }
    var liteRt by remember { mutableStateOf(true) }
    var rifeDownloading by remember { mutableStateOf(false) }
    var rifePct by remember { mutableIntStateOf(0) }
    var rifeTick by remember { mutableIntStateOf(0) }
    val rifeReady = remember(rifeTick) { RifeRepository.find(context) != null }
    var model by remember { mutableStateOf(ModelCatalog.models.first()) }
    var scale by remember { mutableIntStateOf(2) }
    val cModel = remember(scale, mode, modelTick, model) {
        ModelRepository.findModel(context, model, scale)
    }
    val modelReady = cModel != null
    var sharpen by remember { mutableFloatStateOf(20f) }
    var denoise by remember { mutableFloatStateOf(16f) }
    var detail by remember { mutableFloatStateOf(26f) }
    var format by remember { mutableStateOf("jpg") }
    var chroma by remember { mutableFloatStateOf(15f) }
    var artifact by remember { mutableFloatStateOf(20f) }
    var grain by remember { mutableFloatStateOf(0f) }
    var faceProtect by remember { mutableStateOf(true) }
    var faceDetail by remember { mutableStateOf(false) }
    var stabilize by remember { mutableStateOf(true) }
    var temporal by remember { mutableStateOf(false) }
    var runId by remember { mutableIntStateOf(0) }
    var processJob by remember { mutableStateOf<Job?>(null) }
    var preDownscale by remember { mutableStateOf(false) }
    var focusFix by remember { mutableStateOf(false) }
    var showCWarning by remember { mutableStateOf(false) }
    var quality by remember { mutableIntStateOf(94) }
    var vSharpen by remember { mutableFloatStateOf(12f) }
    var vDenoise by remember { mutableFloatStateOf(10f) }
    var vDetail by remember { mutableFloatStateOf(18f) }
    var vArtifact by remember { mutableFloatStateOf(12f) }
    var vGrain by remember { mutableFloatStateOf(0f) }
    var vQuality by remember { mutableIntStateOf(90) }
    var english by remember { mutableStateOf(false) }
    fun tr(zh: String, en: String) = if (english) en else zh
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { picked -> if (picked != null) {
        runId++; processJob?.cancel(); processJob = null; running = false
        uri = picked; output = null; outputUri = null; status = "已从相册导入"
    } }
    val videoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { picked -> if (picked != null) {
        runId++; processJob?.cancel(); processJob = null; running = false
        videoUri = picked; output = null; outputUri = null; status = "已从相册导入视频"
    } }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }
    LaunchedEffect(Unit) {
        val perms = if (Build.VERSION.SDK_INT >= 33) arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO
        ) else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        permissionLauncher.launch(perms)
    }

    Column(Modifier.fillMaxSize().background(Ink).statusBarsPadding().navigationBarsPadding()
        .verticalScroll(rememberScrollState()).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("澄像", color = Ivory, fontFamily = FontFamily.Serif, fontSize = 30.sp, letterSpacing = 4.sp)
            Spacer(Modifier.weight(1f))
            Text(if (english) "中文" else "EN", color = Amber, fontSize = 12.sp,
                modifier = Modifier.clickable { english = !english }.padding(8.dp))
        }
        Text("CHENGXIANG · ON-DEVICE NCNN · v${BuildConfig.VERSION_NAME}", color = Amber, fontSize = 9.sp, letterSpacing = 2.sp)
        Spacer(Modifier.height(14.dp))
        Row(Modifier.clip(RoundedCornerShape(10.dp)).background(Color.White.copy(alpha = .05f)).padding(3.dp)) {
            listOf("image" to tr("图片", "Photo"), "video" to tr("视频", "Video")).forEach { (v, label) ->
                Text(label, color = if (mediaType == v) Ink else Muted,
                    modifier = Modifier.clip(RoundedCornerShape(7.dp))
                        .background(if (mediaType == v) Amber else Color.Transparent)
                        .clickable {
                            runId++; processJob?.cancel(); processJob = null; running = false
                            mediaType = v; output = null; outputUri = null
                        }.padding(horizontal = 18.dp, vertical = 7.dp))
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("A" to tr("稳定模式", "Stable"), "C" to tr("逐帧 NCNN", "Frame NCNN")).forEach { (v, label) ->
                Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                    .background(if (mode == v) Amber.copy(alpha = .12f) else Color.White.copy(alpha = .03f))
                    .border(1.dp, if (mode == v) Amber.copy(alpha = .5f) else Color.White.copy(alpha = .08f),
                        RoundedCornerShape(12.dp)).clickable { mode = v }.padding(12.dp)) {
                    Text(label, color = if (mode == v) Amber else Ivory, fontWeight = FontWeight.SemiBold)
                    Text(if (v == "A") tr("硬件编码 · 稳定/快", "Hardware · stable/fast") else tr("画质优先 · 慢/发热", "Quality · slow/hot"), color = Muted, fontSize = 10.sp)
                }
            }
        }
        if (mode == "C") {
            Spacer(Modifier.height(8.dp))
            Button(onClick = {
                if (downloading) return@Button
                downloading = true; downloadPct = 0
                scope.launch {
                    runCatching {
                        ModelRepository.downloadSpec(context, model) { p, read, total ->
                            scope.launch { downloadPct = p; downloadRead = read; downloadTotal = total }
                        }
                        modelTick++
                        val loaded = ModelRepository.findModel(context, model, scale)
                        if (loaded == null) {
                            status = "模型下载完成但未找到文件，请重试"
                        } else {
                            val testBmp = android.graphics.Bitmap.createBitmap(32, 32, android.graphics.Bitmap.Config.ARGB_8888)
                            testBmp.eraseColor(android.graphics.Color.GRAY)
                            val tester = NcnnEngine()
                            val opened = tester.open(loaded, gpu = true, threads = 4, safe = true)
                            val testOut = if (opened) tester.upscale(testBmp, scale.coerceAtMost(2), 64) else null
                            tester.close(); testBmp.recycle(); testOut?.recycle()
                            status = if (testOut != null) "模型自检通过 · ${model.label}" else "模型自检失败：推理返回空"
                        }
                    }.onFailure { status = "模型下载失败：${it.message}" }
                    downloading = false
                }
            }, enabled = !downloading, colors = ButtonDefaults.buttonColors(containerColor = Surface)) {
                Text(
                    when {
                        downloading -> if (downloadTotal > 0) "下载模型 $downloadPct% · ${downloadRead / 1048576}/${downloadTotal / 1048576}MB" else "连接模型服务器…"
                        cModel != null -> "C 模型就绪 · ${cModel.name}"
                        else -> "下载 ${model.label}（约${model.sizeMb}MB）"
                    }, color = if (cModel != null) Amber else Ivory
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("MAX 画质预设", "MAX quality preset"), color = Amber, fontSize = 11.sp,
                modifier = Modifier.clip(RoundedCornerShape(8.dp))
                    .background(Amber.copy(alpha = .12f))
                    .clickable {
                        mode = "C"; scale = 4
                        model = ModelCatalog.models.first { it.id == "esrgan" }
                        sharpen = 65f; denoise = 8f; detail = 80f
                        chroma = 5f; artifact = 5f; grain = 0f
                        faceProtect = false; faceDetail = true; quality = 100
                        vSharpen = 55f; vDenoise = 8f; vDetail = 70f; vArtifact = 5f
                        vQuality = 100; temporal = false
                        status = "MAX: 需要先下载 Real-ESRGAN 模型；C 很慢/热，2K60 非实时"
                    }.padding(horizontal = 10.dp, vertical = 6.dp))
            Spacer(Modifier.width(8.dp))
            Text(tr("C 逐帧 + 4x + 高细节，慢/热", "C + 4x + high detail, slow/hot"),
                color = Muted, fontSize = 10.sp)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("LiteRT 2x 快速内置模型", "LiteRT 2x built-in fast model"), color = Ivory, fontSize = 12.sp)
            Spacer(Modifier.weight(1f))
            Switch(checked = liteRt, onCheckedChange = { liteRt = it })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("C 安全模式（CPU，防 Vulkan 闪退）", "C safe mode (CPU, avoid Vulkan crash)"), color = Ivory, fontSize = 12.sp)
            Spacer(Modifier.weight(1f))
            Switch(checked = cpuSafe, onCheckedChange = { cpuSafe = it })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("GPU 兼容模式（关 fp16 / tile 64）", "GPU compatibility (no fp16 / tile 64)"), color = Ivory, fontSize = 12.sp)
            Spacer(Modifier.weight(1f))
            Switch(checked = gpuSafe, onCheckedChange = { gpuSafe = it })
        }
        Spacer(Modifier.height(8.dp))
        Text(if (mode == "C") tr("C 模式：模型逐帧推理，画质优先；慢/热，2K60 不是实时。",
                "C: per-frame model inference, quality first; slow/hot, 2K60 not realtime.")
            else tr("A 模式：仅本地防抖/硬件编码，不做模型增强；模型和画质参数在 C 才生效。",
                "A: local stabilization/hardware encode only; models/quality apply in C."),
            color = if (mode == "C") Color(0xFFE18374) else Muted, fontSize = 11.sp)
        Spacer(Modifier.height(14.dp))
        Box(Modifier.fillMaxWidth().height(300.dp).clip(RoundedCornerShape(18.dp))
            .background(Color(0xFF0C1117)).border(1.dp, Color.White.copy(alpha = .08f), RoundedCornerShape(18.dp)),
            contentAlignment = Alignment.Center) {
            if (mediaType == "video") {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (videoUri == null) tr("本地视频 A/C 引擎", "Local video A/C engine") else tr("视频已导入", "Video imported"), color = Ivory, fontSize = 20.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(if (videoUri == null) tr("短视频优先 · 2K 输出上限 · 手动选择 A/C", "Short clips · 2K output cap · manual A/C") else videoUri!!.lastPathSegment ?: tr("视频", "Video"), color = Muted, fontSize = 12.sp)
                    Spacer(Modifier.height(14.dp))
                    Button(onClick = { videoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) },
                        colors = ButtonDefaults.buttonColors(containerColor = Amber)) {
                        Icon(Icons.Outlined.Add, null, tint = Ink); Spacer(Modifier.width(6.dp)); Text(tr("导入视频", "Import video"), color = Ink)
                    }
                }
            } else if (uri == null) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(tr("只从系统相册导入", "Import from system gallery only"), color = Ivory, fontSize = 20.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(tr("不申请全盘权限，不读取文件管理器", "No all-files access, no file manager scanning"), color = Muted, fontSize = 12.sp)
                    Spacer(Modifier.height(14.dp))
                    Button(onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                        colors = ButtonDefaults.buttonColors(containerColor = Amber)) {
                        Icon(Icons.Outlined.Add, null, tint = Ink); Spacer(Modifier.width(6.dp)); Text(tr("导入照片", "Import photo"), color = Ink)
                    }
                }
            } else {
                Box(Modifier.fillMaxSize().pointerInput(output != null) {
                    if (output != null) detectHorizontalDragGestures { change, _ ->
                        split = (change.position.x / size.width).coerceIn(0.03f, 0.97f)
                    }
                }) {
                    AsyncImage(model = uri, contentDescription = "原片", modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit)
                    if (output != null) {
                        AsyncImage(model = output, contentDescription = "结果",
                            modifier = Modifier.fillMaxSize().drawWithContent {
                                val scope = this
                                clipRect(right = size.width * split) { scope.drawContent() }
                            }, contentScale = ContentScale.Fit)
                    }
                    Row(Modifier.align(Alignment.TopCenter).padding(8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("原片", color = Ivory.copy(alpha = .8f), fontSize = 10.sp)
                        if (output != null) Text("修复", color = Amber, fontSize = 10.sp)
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                if (mediaType == "image") picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                else videoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
            }, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = Surface)) {
                Icon(Icons.Outlined.FolderOpen, null, tint = Ivory); Spacer(Modifier.width(6.dp))
                Text(tr("从相册导入", "Import from gallery"), color = Ivory)
            }
            Button(onClick = {
                val imageUri = uri
                val video = videoUri
                if (mediaType == "image" && imageUri == null) {
                    status = "请先从相册导入图片"; return@Button
                }
                if (mediaType == "video" && video == null) {
                    status = "请先从相册导入视频"; return@Button
                }
                if (mode == "C" && cModel == null) {
                    status = "C 模式需要先下载模型包"; return@Button
                }
                val thisRun = ++runId
                processJob?.cancel()
                running = true; output = null; outputUri = null
                status = "已启动，准备解码..."
                val startedAt = System.nanoTime()
                processJob = scope.launch {
                    try {
                        if (mediaType == "video") {
                            val file = VideoProcessor(context).process(video!!,
                                java.io.File(context.cacheDir, "cx_video_${System.currentTimeMillis()}.mp4"),
                                mode, cModel, scale, stabilize = stabilize, temporal = false,
                                grain = vGrain.toInt(), focusFix = focusFix, quality = vQuality,
                                denoise = vDenoise.toInt(), artifact = vArtifact.toInt(),
                                detail = vDetail.toInt(), sharpen = vSharpen.toInt(),
                                rifeModel = if (rifeEnabled && rifeReady) RifeRepository.find(context) else null,
                                cpuOnly = cpuSafe, gpuSafe = gpuSafe) { p, s ->
                                scope.launch { if (thisRun == runId) { progress = p; status = s } }
                            }
                            if (thisRun != runId) { file.delete(); return@launch }
                            output = file
                            outputUri = MediaExporter.export(context, file,
                                "CX_${System.currentTimeMillis()}.mp4", "video/mp4")
                            val seconds = (System.nanoTime() - startedAt) / 1_000_000_000.0
                            val r = android.media.MediaMetadataRetriever()
                            val w = runCatching { r.setDataSource(file.absolutePath); r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0 }.getOrDefault(0)
                            val h = runCatching { r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0 }.getOrDefault(0)
                            r.release()
                            val thermal = (context.getSystemService(android.content.Context.POWER_SERVICE) as? PowerManager)?.currentThermalStatus ?: -1
                            lastReport = "耗时 ${"%.1f".format(seconds)}s · ${w}x$h · $mode · ${cModel?.name ?: "local"} · 热状态 $thermal · ${Build.MODEL}"
                            if (thisRun == runId) status = "视频已导出到 DCIM/澄像"
                        } else {
                            val file = engine.enhance(imageUri!!, scale, sharpen, denoise, detail, format, quality,
                                mode = mode, ncnnModel = cModel, chroma = chroma, artifact = artifact,
                                grain = grain, faceProtect = faceProtect, preDownscale = preDownscale,
                                faceDetail = faceDetail, cpuOnly = cpuSafe, gpuSafe = gpuSafe, liteRt = liteRt) { p, s ->
                                scope.launch { if (thisRun == runId) { progress = p; status = s } }
                            }
                            if (thisRun != runId) { file.delete(); return@launch }
                            output = file
                            val mime = when (format) { "png" -> "image/png"; "webp" -> "image/webp"; else -> "image/jpeg" }
                            outputUri = MediaExporter.export(context, file,
                                "CX_${System.currentTimeMillis()}.$format", mime)
                            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            android.graphics.BitmapFactory.decodeFile(file.absolutePath, opts)
                            val seconds = (System.nanoTime() - startedAt) / 1_000_000_000.0
                            val thermal = (context.getSystemService(android.content.Context.POWER_SERVICE) as? PowerManager)?.currentThermalStatus ?: -1
                            lastReport = "耗时 ${"%.1f".format(seconds)}s · ${opts.outWidth}x${opts.outHeight} · $mode · ${cModel?.name ?: "local"} · 热状态 $thermal · ${Build.MODEL}"
                            if (thisRun == runId) status = "已导出到 Pictures/澄像"
                        }
                    } catch (t: Throwable) {
                        if (thisRun == runId) status = t.message ?: "处理失败"
                    } finally {
                        if (thisRun == runId) running = false
                    }
                }
            }, modifier = Modifier.weight(1f),
                enabled = !running,
                colors = ButtonDefaults.buttonColors(containerColor = Amber)) {
                Icon(Icons.Rounded.AutoAwesome, null, tint = Ink); Spacer(Modifier.width(6.dp))
                Text(if (running) "$progress%" else tr("开始修复", "Start"), color = Ink)
            }
        }
        if (running) {
            TextButton(onClick = {
                runId++
                processJob?.cancel(); processJob = null
                running = false
                status = "已取消"
            }) { Text(tr("取消处理", "Cancel"), color = Color(0xFFE18374)) }
        }
        Spacer(Modifier.height(8.dp))
        if (running) {
            LinearProgressIndicator(progress = { progress.coerceIn(0, 100) / 100f },
                modifier = Modifier.fillMaxWidth(), color = Amber)
        }
        Text(if (running) "处理中 $progress% · $status" else status,
            color = if (running) Amber else Muted, fontSize = 12.sp)
        if (lastReport.isNotBlank() && !running) {
            Text(lastReport, color = Muted, fontSize = 10.sp)
        }
        run {
            val crash = java.io.File(context.filesDir, "last_crash.txt")
            if (crash.exists()) {
                TextButton(onClick = {
                    val txt = runCatching { crash.readText() }.getOrElse { "读取失败" }
                    val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("澄像崩溃日志", txt.takeLast(6000)))
                    status = "崩溃日志已复制，请粘贴发给开发者"
                }) { Text("复制上次崩溃日志", color = Color(0xFFE18374)) }
            }
            if (Build.VERSION.SDK_INT >= 30) {
                TextButton(onClick = {
                    val txt = runCatching {
                        val am = context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                        val reasons = am.getHistoricalProcessExitReasons(context.packageName, 0, 3)
                        reasons.joinToString("\n---\n") { r ->
                            val trace = runCatching {
                                r.traceInputStream?.bufferedReader()?.use { it.readText() }
                            }.getOrNull() ?: ""
                            "reason=${r.reason} status=${r.status} desc=${r.description} time=${r.timestamp}\n${trace.takeLast(3000)}"
                        }.ifBlank { "无历史退出记录" }
                    }.getOrElse { "读取失败：${it.message}" }
                    val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("澄像退出原因", txt.takeLast(6000)))
                    status = "上次退出原因已复制，请粘贴发给开发者"
                }) { Text("复制上次退出原因", color = Color(0xFFE18374)) }
            }
        }
        if (outputUri != null) {
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = {
                val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = if (mediaType == "video") "video/mp4" else "image/jpeg"
                    putExtra(android.content.Intent.EXTRA_STREAM, outputUri)
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(android.content.Intent.createChooser(intent, "分享澄像作品"))
            }) { Icon(Icons.Outlined.Share, null, tint = Amber); Text(tr("分享结果", "Share"), color = Amber) }
            TextButton(onClick = {
                val mime = context.contentResolver.getType(outputUri!!) ?: "image/jpeg"
                val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                    setDataAndType(outputUri, mime)
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                runCatching { context.startActivity(intent) }
            }) { Text(tr("打开结果", "Open"), color = Amber) }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(1, 2, 3, 4).forEach { s ->
                Text("${s}×", color = if (scale == s) Ink else Muted,
                    modifier = Modifier.clip(CircleShape).background(if (scale == s) Amber else Surface)
                        .clickable { scale = s }.padding(horizontal = 13.dp, vertical = 7.dp))
            }
        }
        Spacer(Modifier.height(10.dp))
        if (mediaType == "image") {
            SliderRow(tr("锐化", "Sharpen"), sharpen, 0f, 100f) { sharpen = it }
            SliderRow(tr("亮度降噪", "Luma denoise"), denoise, 0f, 100f) { denoise = it }
            SliderRow(tr("细节恢复", "Detail"), detail, 0f, 100f) { detail = it }
            SliderRow(tr("色彩降噪", "Chroma denoise"), chroma, 0f, 100f) { chroma = it }
            SliderRow(tr("压缩还原", "Deblock"), artifact, 0f, 100f) { artifact = it }
            SliderRow(tr("胶片颗粒", "Grain"), grain, 0f, 100f) { grain = it }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("人脸保护（降噪/锐化降权，不磨皮）", "Face guard (reduce sharpening/denoise, no smoothing)"), color = Ivory, fontSize = 12.sp)
                Spacer(Modifier.weight(1f))
                Switch(checked = faceProtect, onCheckedChange = { faceProtect = it })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("Face Detail 局部纹理增强（非生成式）", "Face Detail (local texture, not generative)"), color = Ivory, fontSize = 12.sp)
                Spacer(Modifier.weight(1f))
                Switch(checked = faceDetail, onCheckedChange = { faceDetail = it })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("预降采样（仅大图）", "Pre-downscale (large photos)"), color = Ivory, fontSize = 12.sp)
                Spacer(Modifier.weight(1f))
                Switch(checked = preDownscale, onCheckedChange = { preDownscale = it })
            }
            SliderRow(tr("图片质量", "Photo quality"), quality.toFloat(), 60f, 100f) { quality = it.toInt() }
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("jpg", "png", "webp").forEach { f ->
                    Text(f.uppercase(), color = if (format == f) Ink else Muted,
                        modifier = Modifier.clip(CircleShape).background(if (format == f) Amber else Surface)
                            .clickable { format = f }.padding(horizontal = 13.dp, vertical = 7.dp))
                }
            }
        } else {
            Text(tr("视频专用参数", "Video settings"), color = Amber, fontSize = 10.sp, letterSpacing = 1.sp)
            SliderRow(tr("视频锐化", "Video sharpen"), vSharpen, 0f, 100f) { vSharpen = it }
            SliderRow(tr("视频降噪", "Video denoise"), vDenoise, 0f, 100f) { vDenoise = it }
            SliderRow(tr("视频细节", "Video detail"), vDetail, 0f, 100f) { vDetail = it }
            SliderRow(tr("视频去块", "Video deblock"), vArtifact, 0f, 100f) { vArtifact = it }
            SliderRow(tr("视频颗粒", "Video grain"), vGrain, 0f, 100f) { vGrain = it }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("视频防抖（平移裁切）", "Video stabilization (crop)"), color = Ivory, fontSize = 12.sp)
                Spacer(Modifier.weight(1f))
                Switch(checked = stabilize, onCheckedChange = { stabilize = it })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("Focus Fix 对焦修复", "Focus Fix"), color = Ivory, fontSize = 12.sp)
                Spacer(Modifier.weight(1f))
                Switch(checked = focusFix, onCheckedChange = { focusFix = it })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("RIFE 60fps 插帧", "RIFE 60fps interpolation"), color = Ivory, fontSize = 12.sp)
                Spacer(Modifier.weight(1f))
                Switch(checked = rifeEnabled, onCheckedChange = { rifeEnabled = it })
            }
            if (rifeEnabled && !rifeReady) {
                Button(onClick = {
                    if (rifeDownloading) return@Button
                    rifeDownloading = true; rifePct = 0
                    scope.launch {
                        runCatching {
                            RifeRepository.download(context) { p, _, _ -> scope.launch { rifePct = p } }
                            val rm = RifeRepository.find(context) ?: error("RIFE 文件缺失")
                            val a = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
                            val b = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
                            a.eraseColor(android.graphics.Color.DKGRAY); b.eraseColor(android.graphics.Color.LTGRAY)
                            val eng = RifeEngine()
                            var ok = eng.open(rm, gpu = false, threads = 4)
                            var mid = if (ok) eng.interpolate(a, b) else null
                            if (mid == null) { eng.close(); ok = eng.open(rm, gpu = false, threads = 4); mid = if (ok) eng.interpolate(a, b) else null }
                            eng.close(); a.recycle(); b.recycle(); mid?.recycle()
                            if (mid == null) error("RIFE 自检失败：推理返回空")
                        }
                            .onSuccess { rifeTick++; status = "RIFE 自检通过" }
                            .onFailure { status = "RIFE 下载/自检失败：${it.message}" }
                            .onFailure { status = "RIFE 下载失败：${it.message}" }
                        rifeDownloading = false
                    }
                }, enabled = !rifeDownloading, colors = ButtonDefaults.buttonColors(containerColor = Surface)) {
                    Text(if (rifeDownloading) "下载 RIFE $rifePct%" else "下载 RIFE 模型（约11MB）", color = Ivory)
                }
            }
            if (rifeEnabled) {
                Text(tr("RIFE 会成倍增加耗时/发热，2K60 仍非实时", "RIFE doubles time/heat; 2K60 still not realtime"),
                    color = Color(0xFFE18374), fontSize = 10.sp)
            }
            SliderRow(tr("视频质量", "Video quality"), vQuality.toFloat(), 60f, 100f) { vQuality = it.toInt() }
            Text("A 模式：硬件防抖/编码，参数主要服务 C；C 模式逐帧 NCNN 才吃这些质量参数。",
                color = Muted, fontSize = 10.sp)
        }
        Spacer(Modifier.height(12.dp))
        Text(tr("模型 / 领域", "Model / domain"), color = Amber, fontSize = 10.sp, letterSpacing = 2.sp)
        Spacer(Modifier.height(6.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ModelCatalog.models.forEach { m ->
                Text(m.label, color = if (model.id == m.id) Ink else Muted,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp))
                        .background(if (model.id == m.id) Amber else Surface)
                        .clickable {
                            model = m
                            sharpen = m.sharpen; denoise = m.denoise; detail = m.detail
                        }.padding(horizontal = 12.dp, vertical = 8.dp))
            }
        }
        Spacer(Modifier.height(4.dp))
        Text("${model.domain} · 原生 ${model.nativeScale}x · 约 ${model.sizeMb}MB · ${if (modelReady) "已下载" else "未下载"} · ${model.note}",
            color = if (modelReady) Amber else Muted, fontSize = 10.sp)
        if (mode == "A") {
            Spacer(Modifier.height(4.dp))
            Text(tr("A 模式不跑模型，点这里切到 C 才会用到该模型", "A does not use models — tap to switch to C"),
                color = Color(0xFFE18374), fontSize = 10.sp,
                modifier = Modifier.clickable { mode = "C" })
        }
        Spacer(Modifier.height(8.dp))
        Text(tr("防崩坏：不做生成式人脸、不自动调色；锐化受局部极值夹紧。C 模式人脸特写建议切 A。", "Safety: no generative faces, no auto color; sharpening is headroom-clamped. Use A for face close-ups in C."),
            color = Muted, fontSize = 10.sp)
        Spacer(Modifier.height(30.dp))
    }
    if (showCWarning) {
        AlertDialog(
            onDismissRequest = { showCWarning = false },
            title = { Text(tr("启用 C 逐帧 NCNN？", "Enable C Frame NCNN?")) },
            text = { Text(tr("C 模式会逐帧推理：很慢、发热大，2K60 不是实时；建议先用 5–10 秒短片段。A 模式是稳定快速路线。", "C runs NCNN on every frame: slow/hot, 2K60 is not realtime. Test 5–10s clips first. A is the fast stable path.")) },
            confirmButton = {
                TextButton(onClick = { mode = "C"; showCWarning = false }) { Text(tr("仍要用 C", "Use C")) }
            },
            dismissButton = {
                TextButton(onClick = { showCWarning = false }) { Text(tr("改用 A", "Use A")) }
            }
        )
    }
}

@Composable
private fun SliderRow(label: String, value: Float, min: Float, max: Float, onChange: (Float) -> Unit) {
    Column(Modifier.padding(vertical = 4.dp)) {
        Row { Text(label, color = Ivory, fontSize = 13.sp); Spacer(Modifier.weight(1f))
            Text("${value.toInt()}", color = Amber, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
        Slider(value = value, onValueChange = onChange, valueRange = min..max,
            colors = SliderDefaults.colors(thumbColor = Amber, activeTrackColor = Amber,
                inactiveTrackColor = Color.White.copy(alpha = .1f)))
    }
}
