package cn.seventzs.agent.mcp

/** Local, deliberately narrow extraction. No incomplete or inferred place goes to a provider. */
internal data class RideIntent(val trip:RideTrip,val direct:Boolean)

private val rideWord=Regex("打车|叫车|网约车|出租车|车费|车价|打的")
private val fareWord=Regex("询价|查价|车费|车价|比价|报价|多少(?:钱|元|块)|估价|费用|便宜|贵不贵|价钱|价格|要花多少|打车多少|打车贵吗")
private val unsuitable=Regex("叫辆车|打个车|代叫|订车|叫个车|下单|取消|确认用车|付款|支付|转账|接单|订单|给我叫车|帮我叫车|预约")
private val pair=Regex("""(?:^|从)([^，,。？！?!]{1,60}?)(?:出发)?(?:打车|叫车|乘网约车|坐出租车)?(?:到|去|前往)([^，,。？！?!]{1,70})""")
private val tail=Regex("""(?:的?打车|叫车|坐出租车|网约车|出租车|车费|车价|比价|最便宜|大概|差不多|费用|多少钱|要多少|价格|预估|预计|能不能|需要多少|贵不贵|要花|要几块|哪家|便宜|哪个平台|要多久).*""")
private val namedCity=Regex("""^([\p{IsHan}]{2,9}?(?:市|自治州|地区|盟))(.+)$""")
private val readyText=Regex("""^(?:帮我|请|请帮我)?(?:查查|查询|查一下)?从([\p{IsHan}]{2,6}市[\p{IsHan}A-Za-z0-9·-]{2,24}?)(?:打车)?(?:到|去)([\p{IsHan}]{2,6}市[\p{IsHan}A-Za-z0-9·-]{2,24}?)[,，]?(?:高德)?(?:打车|网约车|车费)?(?:需要|要|大约|大概)?(?:多少钱|多少元|预估价|价格|费用|车费|询价)[?？。]?$""")

internal fun rideIntent(input:String):RideIntent? {
    if(input.length>250) return null
    val raw=input.trim()
    val text=raw.filterNot { it.isWhitespace() }
    if(!rideWord.containsMatchIn(text) || !fareWord.containsMatchIn(text) ||
        unsuitable.containsMatchIn(text) ||
        Regex("滴滴|曹操|不要|不用|别查|不[打叫]车|怎么接入|是什么|什么意思|明天|后天|明早|明晚|今晚|[0-9]{1,2}[:：点]|分钟后").containsMatchIn(text))
        return null
    val phrase=if("从" in text) "从"+text.substringAfterLast("从") else text
    val match=pair.find(phrase.removePrefix("从"))
    fun splitCity(what:String):Pair<String,String> {
        val clean=what.replace(tail,"").removeSuffix("的").trim()
        val matched=namedCity.matchEntire(clean)
        return if(matched==null) "" to clean else matched.groupValues[1] to matched.groupValues[2]
    }
    val (city,origin)=splitCity(match?.groupValues?.get(1).orEmpty())
    val (endCity,destination)=splitCity(match?.groupValues?.get(2)
        ?:Regex("(?:去|到)([^，,。？！?!]+)").find(text)?.groupValues?.get(1).orEmpty())
    val trip=RideTrip(city,origin,endCity,destination)
    val exact=readyText.matchEntire(raw)
    val direct=trip.issue()==null && city==endCity && exact!=null &&
        city+origin==exact.groupValues[1] && endCity+destination==exact.groupValues[2] &&
        !Regex("再|然后|另外|或者|还是|顺路|途经|经过|现在|同时|不要|改成|只看|位置|定位|电话|\\d{7}").containsMatchIn(text)
    return RideIntent(trip,direct)
}
