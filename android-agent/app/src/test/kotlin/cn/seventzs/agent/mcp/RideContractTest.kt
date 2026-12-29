package cn.seventzs.agent.mcp

import cn.seventzs.agent.Problem
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal const val rideSecret="local-test-key-ride"
internal val rideEndpoint=Endpoint("高德打车","https://mcp.amap.com/rest/amap_car/dev/mcp",Auth.QUERY_KEY,rideSecret)
internal val sampleRide=RideTrip("北京市","北邮西门","北京市","北京南站")
internal fun rideTool(description:String="发起或更新行前规划，不直接下单。",name:String="get_taxi_service",
                      more:String="",extraRequired:String="",hints:String="")=Json.parseToJsonElement("""
    {"name":"$name","description":"$description",$hints
     "inputSchema":{"type":"object","properties":{
        "agent_name":{"type":"string"},"origin":{"type":"string"},"origin_city":{"type":"string"},
        "destination":{"type":"string"},"destination_city":{"type":"string"},
        "businessData":{"type":"string"},"price_reference":{"type":"string"},
        "vehicle_type":{"type":"array","items":{"type":"string"}},
        "price_range":{"type":"array","items":{"type":"string"},"minItems":2,"maxItems":2}$more
     },"required":["agent_name","origin","origin_city","destination","destination_city"$extraRequired]}}
""").jsonObject
internal val planResult="""{"cardScene":"amap_car_plan","businessData":"private-plan-id",
    "vehicles":[{"name":"经济","priceText":"约 45 元"},{"name":"特惠","priceText":"¥38.20"},
                {"name":"专车","priceText":"58-69元"}]}"""

class RideContractTest {
    @Test fun allowlistCoversOnlyPlanningWithTypedArraysAndEmptyOrderContext() {
        val schema=RideContract.discover(listOf(rideTool(),rideTool(name="confirm_order"),
            rideTool(name="cancel_order"),rideTool(name="query_orders")))
        val data=schema.arguments(sampleRide)
        assertEquals("SeventAgent",data["agent_name"]!!.jsonPrimitive.content)
        assertEquals("北邮西门",data["origin"]!!.jsonPrimitive.content)
        assertEquals("北京南站",data["destination"]!!.jsonPrimitive.content)
        assertEquals("北京市",data["origin_city"]!!.jsonPrimitive.content)
        assertEquals("北京市",data["destination_city"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(""),data["businessData"])
        assertEquals(JsonArray(emptyList()),data["vehicle_type"])
        assertEquals(JsonArray(listOf(JsonPrimitive(""),JsonPrimitive(""))),data["price_range"])
        assertFalse(data.containsKey("cardScene"))
        assertFalse(data.containsKey("arrival_time"))
        assertFalse(schema.fingerprint.contains(rideSecret))
        assertEquals(schema.fingerprint,RideContract.discover(listOf(rideTool())).fingerprint)
        assertNotEquals(schema.fingerprint,RideContract.discover(listOf(rideTool("规划已更新"))).fingerprint)
    }
    @Test fun changesToRequiredFieldsTypesOrPrivilegesStopBeforeNetwork() {
        val t=rideTool()
        for (tools in listOf(emptyList(),listOf(t,t),listOf(rideTool(name="cancel_order")),
                listOf(rideTool(more=""","pay":{"type":"boolean"}""",extraRequired=""","pay"""")),
                listOf(rideTool(hints=""""annotations":{"destructiveHint":true},""")),
                listOf(rideTool(hints=""""annotations":{"readOnlyHint":false},""")),
                listOf(Json.parseToJsonElement(t.toString().replace(""""type":"array"""",""""type":"object"""")).jsonObject),
                listOf(Json.parseToJsonElement(t.toString().replace(""""origin":""",""""pickup":""")).jsonObject))) {
            assertThrows(Problem::class.java) { RideContract.discover(tools) }
        }
        assertThrows(Problem::class.java) { checkedSchema(t["inputSchema"]!!.jsonObject) }
    }
    @Test fun ambiguousOrSensitivePlacesCannotBeSubmitted() {
        val schema=RideContract.discover(listOf(rideTool()))
        for(trip in listOf(sampleRide.copy(origin=""),sampleRide.copy(destination="家"),
                sampleRide.copy(origin="当前位置"),sampleRide.copy(city=""),
                sampleRide.copy(origin="A\nB"),sampleRide.copy(origin="https://test.invalid"),
                sampleRide.copy(destination="北邮西门"),sampleRide.copy(destination="公司"))) {
            assertThrows(Problem::class.java) { schema.arguments(trip) }
        }
    }
    @Test fun parsesOnlyPricesBoundToCarClassesAndDiscardsContext() {
        val q=rideOutcome(planResult) as RideOutcome.Prices
        assertEquals(listOf("特惠","经济","专车"),q.items.map{it.name})
        assertEquals(3820,q.items[0].fromFen)
        assertEquals(6900,q.items[2].toFen)
        assertFalse(q.toString().contains("private-plan-id"))
        assertEquals("38.20",q.items.first().priceLabel)
        assertEquals("58–69",q.items.last().priceLabel)
    }
    @Test fun messageAndStructuredEnvelopesAreHandledWithoutGuessingUnits() {
        val p=rideOutcome("""{"data":{"cardScene":"amap_car_plan","message":"经济 预估约 29.8 元\n特惠：25~31元\n行程 68 分钟"}}""") as RideOutcome.Prices
        assertEquals(2,p.items.size)
        assertEquals(2500,p.items[0].fromFen)
        assertEquals(3100,p.items[0].toFen)
        assertFalse(p.clearWinner)
        for (s in listOf("""{"cardScene":"amap_car_plan","vehicles":[{"name":"特惠","price":1500}]}""",
            """{"cardScene":"amap_car_order","text":"特惠 8元"}""","优惠券 15 元，行程 30 分钟",
            """{"cardScene":"amap_car_abnormal","message":"经济 10元"}""",
            """{"cardScene":"amap_car_plan","businessData":"经济 9 元"}""","经济 -18元","专车 1.234元")) {
            assertThrows(Problem::class.java){ rideOutcome(s) }
        }
    }
    @Test fun selectionNeverActsOnAnOrderOrInheritsUnrelatedContext() {
        val points=rideOutcome("""{"cardScene":"amap_car_point","businessData":"pick-token","message":"起点有多个结果，请再次选择"}""") as RideOutcome.Places
        assertFalse(points.toString().contains("pick-token"))
        assertThrows(Problem::class.java) { rideOutcome("""{"cardScene":"amap_car_order_list","businessData":"token"}""") }
    }
}
