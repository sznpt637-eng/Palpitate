package cn.seventzs.agent.qa

import cn.seventzs.agent.mcp.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * AndroidTest only. All calls terminate in the application interceptor. Never
 * forwards to DNS, a socket, or an online model. The host picks tool names AFTER
 * freezing the APK. This checks discovery and execution, not model intelligence.
 */
internal class PilotService(private val suffix:String) {
    val endpoint=Endpoint("离线演示","https://test.invalid/mcp",Auth.BEARER,"qa-credential-$suffix")
    val second=Endpoint("离线换算","https://units.invalid/mcp",Auth.NONE,"")
    val locate="locate_$suffix"
    val travel="time_$suffix"
    val conversion="units_$suffix"
    val valueField="amount_$suffix"
    val modelToken="model-test-$suffix"
    val mapSecret="fixture-map-$suffix"
    val mapTool="place_$suffix"
    val webTool="web_search_exa"
    var conversionMode=false
    var transitMode=false
    @Volatile var interruptedReads=0
        private set
    val geoTool = "maps_geo"
    val transitTool = "maps_direction_transit_integrated"
    var calls=0
    var lists=0
    var requests=0
    val names=mutableListOf<String>()
    private val startMs=android.os.SystemClock.elapsedRealtime()
    private val events=ConcurrentLinkedQueue<JSONObject>()
    private fun trace(event:String, name:String):JSONObject = JSONObject()
        .put("elapsedMs",android.os.SystemClock.elapsedRealtime()-startMs)
        .put("event",event).put("name",name)

    /** Synthetic fixture traffic only. Never persist request headers, conversation or prompts. */
    fun evidence():String {
        check(answers.isEmpty())
        return JSONObject().put("offline",true).put("suffix",suffix).put("events",JSONArray(events.toList()))
            .toString(2).also { check(endpoint.secret !in it && modelToken !in it && mapSecret !in it) }
    }
    private val answers=ConcurrentLinkedQueue<Pair<String,JSONObject>>()
    val client=OkHttpClient.Builder().addInterceptor { chain ->
        val request=chain.request()
        val body=JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
        check(!body.toString().contains(endpoint.secret))
        check(mapSecret !in body.toString())
        check(!body.toString().contains(modelToken))
        val reply=Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        if (request.url.host=="model.invalid") {
            check(request.header("Authorization")=="Bearer $modelToken")
            check(request.url.encodedPath=="/v1/chat/completions")
            val (name,args)=checkNotNull(answers.poll())
            val available=body.getJSONArray("tools")
            val functions=(0 until available.length()).map {
                available.getJSONObject(it).getJSONObject("function")
            }
            check(functions.none { it.getString("name").endsWith("_request_taxi") ||
                it.getString("name").endsWith("_web_fetch_exa") })
            val selected=functions.single {
                val actual=it.getString("name")
                actual==name || actual.endsWith("_$name")
            }
            val actual=selected.getString("name")
            if (name==webTool) {
                val schema=selected.getJSONObject("parameters")
                val required=schema.getJSONArray("required")
                check((0 until required.length()).map { required.getString(it) }.toSet()==setOf("query","objective"))
                val fields=schema.getJSONObject("properties")
                check(fields.getJSONObject("numResults").getString("type")=="number")
                check(fields.getJSONObject("objective").getInt("maxLength")==4096)
            }
            val messages=body.getJSONArray("messages")
            val last=messages.getJSONObject(messages.length()-1)
            val picked=trace("scriptedModel",actual)
            if (transitMode) {
                check(name==geoTool || name==transitTool)
                check(functions.none { it.getString("name").contains("extra_lookup") })
                if (last.getString("role")=="tool") {
                    val location=JSONObject(last.getString("content")).getString("location")
                    check(location == if(name==geoTool) "116.1,39.1" else "116.2,39.2")
                    picked.put("previousToolResultChecked",true)
                }
            }
            if(name=="finish") {
                check(last.getString("role")=="tool")
                val received=JSONObject(last.getString("content"))
                if(names.last()==mapTool || names.last()==webTool) {
                    check(received.getString("offline_result")==names.last())
                } else if (conversionMode) {
                    check(received.getDouble("metres")==1.5)
                } else {
                    check(received.getInt("duration_seconds")==if(calls==3) 2160 else 2880)
                }
                picked.put("previousToolResultChecked",true)
            }
            check(!conversionMode || !messages.toString().contains("北邮西门"))
            events.add(picked)
            val fn=JSONObject().put("name",actual).put("arguments",args.toString())
            val call=JSONObject().put("type","function").put("id","s"+(++requests)).put("function",fn)
            val msg=JSONObject().put("role","assistant").put("tool_calls",JSONArray().put(call))
            val choice=JSONObject().put("finish_reason","tool_calls").put("message",msg)
            val data=JSONObject().put("choices",JSONArray().put(choice))
            reply.body(data.toString().toResponseBody(json)).build()
        } else {
            check(request.url.encodedPath=="/mcp")
            check(request.url.isHttps)
            val host=request.url.host
            when(host) {
                "mcp.amap.com" -> {
                    check(request.url.queryParameterNames==setOf("key"))
                    check(request.url.queryParameterValues("key")==listOf(mapSecret))
                    check(request.header("Authorization")==null)
                }
                "mcp.exa.ai" -> {
                    check(request.url.query==null && request.header("Authorization")==null)
                    check(mapSecret !in request.headers.toString())
                }
                "units.invalid" -> check(conversionMode && request.header("Authorization")==null)
                "test.invalid" -> check(!conversionMode && request.header("Authorization")=="Bearer "+endpoint.secret)
                else -> error("unknown fixture host")
            }
            val method=body.getString("method")
            if(method!="tools/call") events.add(trace("mcp",method).put("host",request.url.host))
            if(method!="initialize") check(request.header("MCP-Session-Id")=="test-session-$suffix")
            val response=JSONObject().put("jsonrpc","2.0").put("id",body.opt("id"))
            val params=body.optJSONObject("params") ?: JSONObject()
            when(method) {
                "initialize" -> {
                    reply.header("MCP-Session-Id","test-session-$suffix")
                    response.put("result",JSONObject().put("protocolVersion","2025-06-18")
                        .put("capabilities",JSONObject().put("tools",JSONObject()))
                        .put("serverInfo",JSONObject().put("name","fixture").put("version","1")))
                }
                "notifications/initialized" -> return@addInterceptor reply.code(202).body("".toResponseBody()).build()
                "tools/list" -> {
                    lists++
                    val result=JSONObject()
                    val def=when {
                        host=="mcp.amap.com" && transitMode -> definition(geoTool,"查询地址坐标","address","string")
                        host=="mcp.amap.com" -> definition(mapTool,"只读查询地点","keywords","string")
                        host=="mcp.exa.ai" -> definition(webTool,"搜索公开的网页","query","string").apply {
                            val schema=getJSONObject("inputSchema")
                            val properties=schema.getJSONObject("properties")
                            properties.getJSONObject("query").put("minLength",1)
                            properties.put("objective",JSONObject().put("type","string").put("minLength",1).put("maxLength",4096))
                            properties.put("numResults",JSONObject().put("type","number"))
                            schema.getJSONArray("required").put("objective")
                        }
                        conversionMode -> definition(conversion,"厘米换算为米",valueField,"number")
                        !params.has("cursor") -> {
                            result.put("nextCursor","pageTwo")
                            definition(locate,"按名称查询地点","label","string")
                        }
                        else -> {
                            check(params.getString("cursor")=="pageTwo")
                            definition(travel,"按起终点和出行方式查询总耗时","route","string")
                        }
                    }
                    val listed=JSONArray().put(def)
                    when(host) {
                        "mcp.amap.com" -> if (transitMode) {
                            listed.put(definition(transitTool,"查询公交地铁路线","origin","string").apply {
                                val schema=getJSONObject("inputSchema")
                                val properties=schema.getJSONObject("properties")
                                properties.getJSONObject("origin").put("description","起点经纬度")
                                for (key in listOf("destination","city","cityd")) {
                                    properties.put(key,JSONObject().put("type","string")
                                        .put("description",if(key=="destination") "终点经纬度" else "城市"))
                                    schema.getJSONArray("required").put(key)
                                }
                            })
                            repeat(9) { listed.put(definition("extra_lookup_$it","查询信息","q","string")) }
                        } else listed.put(definition("request_taxi","发起打车请求","origin","string"))
                        "mcp.exa.ai" -> listed.put(definition("web_fetch_exa","按网址读取网页","urls","array"))
                    }
                    response.put("result",result.put("tools",listed))
                }
                "tools/call" -> {
                    val name=params.getString("name")
                    val args=params.getJSONObject("arguments")
                    if (transitMode && name==geoTool && calls==8 && interruptedReads==0) {
                        check(args.getString("address")=="北京南站" && args.length()==1)
                        events.add(trace("interruptedRead",name).put("host",host).put("arguments",args))
                        interruptedReads++
                        throw java.io.IOException("offline pilot simulated one interrupted read")
                    }
                    check(args.length()==when(name) { webTool -> 3; transitTool -> 4; else -> 1 })
                    val result=when(name) {
                        geoTool -> {
                            check(transitMode && host=="mcp.amap.com" && (calls in 7..8 || calls in 10..11))
                            val first = calls==7 || calls==10
                            check(args.getString("address")==if(first) "北邮西门" else "北京南站")
                            JSONObject().put("location", if(first) "116.1,39.1" else "116.2,39.2")
                        }
                        transitTool -> {
                            check(transitMode && host=="mcp.amap.com" && (calls==9 || calls==12))
                            check(args.getString("origin")=="116.1,39.1" && args.getString("destination")=="116.2,39.2")
                            check(args.getString("city")=="北京" && args.getString("cityd")=="北京")
                            if (calls==12) fiveOptions() else JSONObject("""{"origin":"116.1,39.1","destination":"116.2,39.2","transits":[
                                {"duration":"2461","distance":"12500","walking_distance":"150",
                                "segments":[{"walking":{"distance":"150","duration":"120"}},
                                {"bus":{"buslines":[{"type":"地铁线路","duration":"986","name":"地铁16号线(演示北--演示南)",
                                "departure_stop":{"name":"演示北站"},"arrival_stop":{"name":"演示南站"}}]}}]},
                                {"duration":"2700","segments":[{"bus":{"buslines":[{"type":"普通公交","name":"1路(甲--地铁乙站)",
                                "departure_stop":{"name":"演示甲站"},"arrival_stop":{"name":"演示乙站"}}]}}]},
                                {"duration":"3900"}
                            ]}""")
                        }
                        mapTool -> {
                            check(host=="mcp.amap.com" && args.getString("keywords")=="北京南站")
                            JSONObject().put("offline_result",name)
                        }
                        webTool -> {
                            check(host=="mcp.exa.ai" && args.getString("query")=="国家自然博物馆参观指南")
                            check(args.getString("objective")=="查找官方参观指南并注明来源" && args.getInt("numResults")==2)
                            JSONObject().put("offline_result",name)
                        }
                        conversion -> {
                            check(conversionMode && args.get(valueField) is Number && args.getDouble(valueField)==150.0)
                            JSONObject().put("metres",args.getDouble(valueField)/100)
                        }
                        locate -> {
                            check(args.getString("label")==listOf("北邮西门","北京南站")[calls])
                            JSONObject().put("location",args.getString("label")+" · 已核对")
                        }
                        travel -> {
                            val rail="地铁" in args.getString("route")
                            check(args.getString("route")=="北邮西门 → 北京南站 · "+(if(calls==2) "驾车" else "地铁"))
                            JSONObject().put("mode",if(rail) "地铁含步行" else "驾车")
                                .put("duration_seconds",if(rail) 2880 else 2160)
                        }
                        else -> error("unexpected tool")
                    }
                    // Only public scenario data after comparison with the known synthetic inputs.
                    events.add(trace("tools/call",name).put("host",request.url.host)
                        .put("arguments",args).put("result",result))
                    names+=name
                    calls++
                    response.put("result",JSONObject().put("structuredContent",result)
                        .put("content",JSONArray().put(JSONObject().put("type","text").put("text",result.toString()))))
                }
                else -> error("unexpected method")
            }
            val data=response.toString()
            if(method=="tools/call") reply.body(("data: "+data+"\r\n\r\n").toResponseBody("text/event-stream".toMediaType())).build()
            else reply.body(data.toResponseBody(json)).build()
        }
    }.build()

    private val json="application/json".toMediaType()
    private fun definition(name:String,desc:String,field:String,type:String)=JSONObject()
        .put("name",name).put("description",desc)
        .put("annotations",JSONObject().put("readOnlyHint",true))
        .put("inputSchema",JSONObject().put("type","object")
            .put("properties",JSONObject().put(field,JSONObject().put("type",type)))
            .put("required",JSONArray().put(field)).put("additionalProperties",false))
    fun next(name:String,key:String,value:Any) { answers.add(name to JSONObject().put(key,value)) }
    // Only the five public example durations/modes are matched. All stops and coordinates are fictitious.
    private fun fiveOptions():JSONObject {
        val plans = JSONArray()
        for ((i, minutes) in listOf(66,59,73,67,70).withIndex()) {
            val isRail = i % 2 == 0
            val line=JSONObject().put("type", if (isRail) "地铁线路" else "普通公交")
                .put("name", if(isRail) "演示地铁线" else "演示公交线")
                .put("departure_stop",JSONObject().put("name","演示北站"))
                .put("arrival_stop",JSONObject().put("name","演示南站"))
            val segments=JSONArray()
                .put(JSONObject().put("walking",JSONObject().put("distance","150").put("duration","120")))
                .put(JSONObject().put("bus",JSONObject().put("buslines",JSONArray().put(line))))
            plans.put(JSONObject().put("duration",(minutes*60).toString()).put("segments",segments))
        }
        return JSONObject().put("origin","116.1,39.1").put("destination","116.2,39.2").put("transits",plans)
    }

    fun transit() {
        next(geoTool,"address","北邮西门")
        next(geoTool,"address","北京南站")
        answers.add(transitTool to JSONObject().put("origin","116.1,39.1").put("destination","116.2,39.2")
            .put("city","北京").put("cityd","北京"))
    }
    fun search() {
        answers.add(webTool to JSONObject().put("query","国家自然博物馆参观指南")
            .put("objective","查找官方参观指南并注明来源").put("numResults",2))
    }
    fun plan(lead:String) {
        answers.add("work_back" to JSONObject().put("date","2026-12-26").put("time","09:00")
            .put("advance",lead).put("preparation","20"))
    }
}
