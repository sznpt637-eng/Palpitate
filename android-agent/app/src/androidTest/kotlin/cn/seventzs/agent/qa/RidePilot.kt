package cn.seventzs.agent.qa

import cn.seventzs.agent.mcp.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject

/** No real key, phone, routing engine or network. All requests stop at this interceptor. */
internal class RidePilot(suffix:String) {
    val key="qa-ride-$suffix"
    @Volatile var calls=0
        private set
    @Volatile var lists=0
        private set
    private val secretPlan="private-context-$suffix"
    private val http=OkHttpClient.Builder().addInterceptor { chain ->
        val request=chain.request()
        check(request.url.host=="mcp.amap.com" && request.url.encodedPath=="/rest/amap_car/dev/mcp")
        check(request.url.queryParameterNames==setOf("key") && request.url.queryParameter("key")==key)
        check(request.header("Authorization")==null)
        val raw=Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        check(key !in raw && secretPlan !in raw)
        val msg=JSONObject(raw)
        val response=Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        val method=msg.getString("method")
        if(method!="tools/call") check("北邮" !in raw && "南站" !in raw)
        val out=when(method) {
            "initialize" -> JSONObject("""{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"mock","version":"1"}}""")
            "notifications/initialized" -> return@addInterceptor response.code(202).body("".toResponseBody()).build()
            "tools/list" -> {
                lists++
                val must=listOf("origin","destination","origin_city","destination_city","agent_name")
                val properties=JSONObject()
                for (field in must+"businessData") properties.put(field,JSONObject().put("type","string"))
                for (field in listOf("vehicle_type","price_range")) properties.put(field,JSONObject("""{"type":"array","items":{"type":"string"}}"""))
                val schema=JSONObject().put("type","object").put("properties",properties).put("required",JSONArray(must))
                val tools=JSONArray()
                for (name in listOf("confirm_order","cancel_order","query_orders","get_taxi_service"))
                    tools.put(JSONObject().put("name",name).put("description","模拟行前规划").put("inputSchema",schema))
                JSONObject().put("tools",tools)
            }
            "tools/call" -> {
                val params=msg.getJSONObject("params")
                check(params.getString("name")=="get_taxi_service")
                val args=params.getJSONObject("arguments")
                check(args.length()==8 && args.getString("agent_name")=="SeventAgent")
                check(args.getString("origin")=="北邮西门" && args.getString("destination")=="北京南站")
                check(args.getString("origin_city")=="北京市" && args.getString("destination_city")=="北京市")
                check(args.getString("businessData").isEmpty() && args.getJSONArray("vehicle_type").length()==0)
                check(args.getJSONArray("price_range").toString()=="[\"\",\"\"]")
                calls++
                val result=JSONObject("""{"cardScene":"amap_car_plan","vehicles":[{"name":"经济","priceText":"约 45 元"},{"name":"特惠","priceText":"¥38.20"},{"name":"专车","priceText":"58-69元"}]}""")
                    .put("businessData",secretPlan)
                if(calls==1) JSONObject().put("structuredContent",result)
                else JSONObject().put("content",JSONArray().put(JSONObject().put("type","text").put("text",result.toString())))
            }
            else -> error("Unexpected MCP method")
        }
        val answer=JSONObject().put("jsonrpc","2.0").put("id",msg.getInt("id")).put("result",out)
        response.body(answer.toString().toResponseBody("application/json".toMediaType())).build()
    }.build()
    fun make(endpoint:Endpoint):McpClient {
        check(endpoint==rideEndpointFor(key))
        return HttpMcpClient(endpoint,http)
    }
}
