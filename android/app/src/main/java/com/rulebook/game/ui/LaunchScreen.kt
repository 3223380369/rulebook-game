package com.rulebook.game.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import com.rulebook.game.CrashGuard
import com.rulebook.game.data.AppRepository

/** 启动模式选择面板（对齐网页/原 v1.6 原生面板的全部功能） */
@Composable
fun LaunchScreen(
    onLocalStart: () -> Unit,
    onConnectPc: (String) -> Unit,
    onImportGguf: () -> Unit,
    onOpenModelPanel: () -> Unit,
) {
    val ctx = LocalContext.current
    val repo = AppRepository.get(ctx)
    var status by remember { mutableStateOf("") }
    var lastCrash by remember { mutableStateOf(CrashGuard.last(ctx)) }
    var starting by remember { mutableStateOf(false) }
    var url by remember { mutableStateOf(com.rulebook.game.engine.Tunables.DEFAULT_PC_URL) }
    val profile = remember { com.rulebook.game.data.DeviceProfile.detect(ctx) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AppColors.bg)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 22.dp, vertical = 36.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("诡夜守则", color = AppColors.red, fontSize = 34.sp, fontWeight = FontWeight.Bold,
            letterSpacing = 6.sp)
        Spacer(Modifier.height(10.dp))
        Text("规则怪谈 · 多本地模型驱动\nKotlin+Compose 原生 APK · 内置 llama.cpp 推理",
            color = AppColors.muted, fontSize = 13.sp, lineHeight = 19.sp)
        Spacer(Modifier.height(20.dp))

        Button(
            onClick = {
                if (!starting) {
                    starting = true
                    status = "正在启动手机本机游戏引擎…（首次启动约 10~30 秒，请耐心等待）"
                    onLocalStart()
                }
            },
            enabled = !starting,
            modifier = Modifier.fillMaxWidth().height(52.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF8F2424)),
            shape = RoundedCornerShape(7.dp),
        ) {
            Text(if (starting) "引擎启动中…请稍候" else "手机本机离线玩（内置 llama.cpp 模型引擎）")
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "无需电脑、无需联网也能玩（默认离线人格开局；进入游戏后点右上角「本地模型部署」可一键下载 Qwen 小模型装进手机本地推理）。当前设备 ${profile.ramGb}GB 内存/${profile.cores} 核，推荐档位：${profile.recommended.removeSuffix(".gguf")}。",
            color = AppColors.muted, fontSize = 12.sp, lineHeight = 17.sp,
        )
        Spacer(Modifier.height(16.dp))
        Text("—— 或者连接电脑上的模型服务端 ——", color = AppColors.gold, fontSize = 13.sp)
        Spacer(Modifier.height(10.dp))

        OutlinedTextField(
            value = url, onValueChange = { url = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            textStyle = LocalTextStyle.current.copy(color = Color.White, fontSize = 13.sp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = AppColors.red, unfocusedBorderColor = AppColors.border),
        )
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = { onConnectPc(url.trim()) },
            modifier = Modifier.fillMaxWidth().height(46.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF352D42)),
        ) { Text("连接电脑游玩（手机控制电脑的大模型）") }
        Spacer(Modifier.height(6.dp))
        Text(
            "填电脑端启动地址；若电脑开了局域网模式，请直接粘贴启动窗口打印的带 ?token= 的完整地址。" +
                "电脑端需先运行 python run_dev.py --lan（或 Rulebook.exe 并设置 RULEBOOK_HOST=0.0.0.0）。",
            color = AppColors.muted, fontSize = 11.sp, lineHeight = 16.sp,
        )

        Spacer(Modifier.height(12.dp))
        OutlinedButton(
            onClick = { onImportGguf(); status = "已发起模型文件导入…" },
            modifier = Modifier.fillMaxWidth().height(46.dp),
        ) { Text("从手机存储导入 GGUF 模型文件（可选）") }
        OutlinedButton(
            onClick = onOpenModelPanel,
            modifier = Modifier.fillMaxWidth().height(46.dp),
        ) { Text("本地模型部署 / 状态") }

        if (status.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Text(status, color = AppColors.green, fontSize = 12.sp)
        }
        lastCrash?.let { crash ->
            Spacer(Modifier.height(10.dp))
            Text(
                "⚠ 检测到上次运行闪退崩溃，点此复制崩溃日志反馈修复",
                color = Color(0xFFEF9D7D), fontSize = 12.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("rulebook_crash", crash))
                        status = "崩溃日志已复制，可粘贴发给开发者"
                    },
            )
            Spacer(Modifier.height(6.dp))
            TextButton(onClick = { CrashGuard.clear(ctx); lastCrash = null }) { Text("清除崩溃日志", fontSize = 12.sp) }
        }
    }
}
