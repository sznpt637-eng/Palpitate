package cn.seventzs.agent.mcp

import cn.seventzs.agent.*
import kotlinx.coroutines.test.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RideChatTest {
    @Test fun onlyClearPresentDayPriceRequestsCanUseTheFareScreen() {
        assertEquals(sampleRide,rideIntent(RIDE_SAMPLE)!!.trip)
        assertTrue(rideIntent(RIDE_SAMPLE)!!.direct)
        val partial=rideIntent("帮我看看从北邮西门到北京南站，打车多少钱？")!!
        assertEquals(RideTrip("","北邮西门","","北京南站"),partial.trip)
        assertFalse(partial.direct)
        val split=rideIntent("从北京市西单打车到天津市天津站多少钱")!!
        assertEquals(RideTrip("北京市","西单","天津市","天津站"),split.trip)
        assertFalse(split.direct)
        for(input in listOf("从北邮西门打车到北京南站要多久",subwayExample,"给我叫车",
                "帮我下单","取消订单","从北京市北邮西门到北京市北京南站，打车多少钱，帮我下单",
                "不要打车，查地铁多少钱", "去北京南站地铁多少钱", "打开高德地图", "明天打车多少钱")) {
            assertNull(input,rideIntent(input))
        }
    }
    @Test fun noModelOrGeneralToolsAndNoKeyInChatDuringRideQuery()=runTest {
        val d=RideDesk(this,{ServiceState(rideEndpoint,true)},{},{error("no network")},{false})
        val a=Agent(this,{Settings()},{},{_,_,_,_-> error("weather")},{error("open")},{error("clock")},
            complete={_,_-> error("no model")})
        a.rides=d
        assertTrue(a.hasSecret(rideSecret))
        assertNotNull(a.validateConfig(Settings(token=rideSecret)))
        a.send("不要发出 "+rideSecret)
        assertTrue(a.lines.last().error)
        assertFalse(a.lines.toString().contains(rideSecret))
        a.send(RIDE_SAMPLE)
        advanceUntilIdle()
        assertTrue(d.visible)
        assertEquals(sampleRide,d.trip)
        assertFalse(d.busy)
        assertNull(d.result)
        assertFalse(a.hasTask)
        d.close()
        a.send("给我叫车")
        assertFalse(d.visible)
        assertTrue(a.lines.last().text.contains("不代下单"))
    }
}
