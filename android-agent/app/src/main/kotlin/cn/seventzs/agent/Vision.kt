package cn.seventzs.agent

import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import dev.xiaoman.api.*
import dev.xiaoman.llm.OpenAiCompatibleClient
import java.io.ByteArrayOutputStream

// Optional, read-only check. Only this locally generated card may leave the device.
internal object Vision {
    fun sample():ByteArray {
        val bitmap=createBitmap(600,300)
        try {
            val canvas=Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            val paint=Paint(Paint.ANTI_ALIAS_FLAG)
            paint.color=Color.rgb(0,105,88)
            paint.textSize=35f
            canvas.drawText("DEMO    /    RIDE",40f,70f,paint)
            paint.textSize=92f
            paint.isFakeBoldText=true
            canvas.drawText("CNY 18.60",40f,208f,paint)
            return ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))
                it.toByteArray()
            }
        } finally { bitmap.recycle() }
    }

    fun client(s:Settings) = OpenAiCompatibleClient(
        ModelConfig(ModelRole.OPERATOR,s.visionUrl,s.visionModel,s.visionToken,timeoutSeconds=25),network)
    suspend fun probe(s:Settings, png:ByteArray=sample(), model:LlmClient=client(s)):String {
        require(s.visionToken.isNotBlank() && s.validate()==null)
        val message=ChatMessage(ChatRole.USER,listOf(ContentPart.Text("只输出图中金额的数字，保留两位小数，不要单位。"),
            ContentPart.ImagePng(png)))
        val result=model.complete(ChatRequest(listOf(message)))
        if(result.toolCalls.isNotEmpty() || result.finishReason!="stop" || result.text.trim()!="18.60")
            throw Problem("未能准确识别示例金额，请核对模型是否支持图片。")
        return "视觉校验通过，识别金额为 18.60 元。"
    }
}
