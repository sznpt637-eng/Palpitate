package cn.seventzs.agent.lab

// The sandbox simulates a small price display. This is a fixed-font reader, not general OCR.
data class PriceImage(val rows: List<String>)

object PriceOcr {
    private val glyphs = listOf("111101101101111", "010110010010111", "111001111100111",
        "111001111001111", "101101111001001", "111100111001111", "111100111101111",
        "111001001001001", "111101111101111", "111101111001111")
    fun render(cents: Int): PriceImage {
        require(cents in 1..99999)
        val digits = cents.toString().padStart(3,'0')
        return PriceImage(List(5) { y ->
            digits.map { glyphs[it.digitToInt()].substring(y*3,y*3+3) }.joinToString("0")
        })
    }

    fun read(image: PriceImage): Int? {
        val rows = image.rows
        val width = rows.firstOrNull()?.length ?: return null
        if (rows.size != 5 || width !in listOf(11,15,19) ||
            rows.any { it.length != width || (3 until width step 4).any { x -> it[x] != '0' } }) return null
        var cents = 0
        for (x in 0 until width step 4) {
            val digit = glyphs.indexOf(rows.joinToString("") { it.substring(x,x+3) })
            if (digit == -1) return null
            cents = cents*10 + digit
        }
        return cents.takeIf { it > 0 }
    }
}

data class UiNode(val id: String, val text: String, val sensitive: Boolean = false,
                  val children: List<UiNode> = emptyList())

data class Screen(val provider: Provider, val query: String, val page: Page,
                  val root: UiNode, val image: PriceImage? = null)

enum class Page { HOME, INPUT, LIST, DETAIL }
enum class Reader(val label: String) { TREE("界面节点"), OCR("数字图片识别") }
data class Quote(val provider: Provider, val cents: Int, val minutes: Int, val reader: Reader) {
    val price get() = "¥" + (cents/100) + "." + (cents%100).toString().padStart(2,'0')
}

object PrivacyFilter {
    // Drop unknown fields and complete sensitive subtrees before exposing data to the planner.
    fun visible(root: UiNode): Map<String,String> {
        val result = mutableMapOf<String,String>()
        fun collect(node: UiNode, depth: Int) {
            if (node.sensitive || depth > 8) return
            if (node.id in setOf("price", "minutes")) {
                check(result.put(node.id, node.text) == null) { "报价字段重复" }
            }
            node.children.forEach { collect(it,depth+1) }
        }
        collect(root,0)
        return result
    }
}

object ModelRouter {
    fun readQuote(screen: Screen, allowImages: Boolean): Quote {
        check(screen.page == Page.DETAIL) { "当前页没有完整报价" }
        val fields = PrivacyFilter.visible(screen.root)
        val minutes = fields["minutes"]?.toIntOrNull()
        check(minutes != null && minutes in 1..180) { "无法核对时间" }
        val raw = fields["price"]
        val reader = if (raw == null) Reader.OCR else Reader.TREE
        val cents = if (raw != null) {
            raw.takeIf { Regex("[0-9]{1,3}[.][0-9]{2}").matches(it) }?.replace(".","")?.toIntOrNull()
        } else {
            check(allowImages) { "本地数字识别已关闭" }
            screen.image?.let(PriceOcr::read)
        }
        check(cents != null && cents in 1..99999) { "无法识别价格，停止比较" }
        return Quote(screen.provider,cents,minutes,reader)
    }
}
