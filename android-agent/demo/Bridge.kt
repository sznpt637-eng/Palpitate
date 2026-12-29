package cn.seventzs.agent.semantic

fun main() {
    val api = js("globalThis")
    var current:Decision?=null
    api.resetLab={ current=null }
    api.readTask={ input:String ->
        val d=SemanticParser.parse(input,current)
        current=d.takeUnless { it.turn==Turn.CLEAR }
        val out=js("({})")
        out.goal=d.goal.label
        out.code=d.goal.name
        out.turn=d.turn.label
        out.route=d.route.label
        out.note=d.note
        out.steps=d.steps.toTypedArray()
        out.needs=d.spec.missing.toTypedArray()
        out.fields=d.spec.fields.map { arrayOf(it.first,it.second) }.toTypedArray()
        out.limits=d.spec.limits.toTypedArray()
        out.pref=d.spec.preferences.toTypedArray()
        out.confirm=d.confirmation
        out.rows=d.options.map { arrayOf(it.name,it.yuan.toString(),it.minutes.toString()) }.toTypedArray()
        out.chosen=d.options.indexOf(d.chosen)
        out
    }
}
