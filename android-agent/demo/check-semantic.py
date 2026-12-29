"""Check file:// interaction and parity with the JVM semantic corpus."""
import json
import sys
from pathlib import Path
from playwright.sync_api import sync_playwright

web=Path(sys.argv[1]).resolve()
corpus=Path(__file__).resolve().parents[1]/'app/build/reports/demo/semantic.json'
with sync_playwright() as api:
    browser=api.chromium.launch()
    page=browser.new_page(viewport={"width":1280,"height":900},offline=True)
    errors,network=[],[]
    page.on('pageerror',lambda e: errors.append(str(e)))
    page.on('request',lambda r: network.append(r.url) if not r.url.startswith('file:') else None)
    page.goto(web.as_uri())
    page.set_default_timeout(12000)
    def txt(tag):
        return page.locator('#'+tag).inner_text()
    def press(s):
        page.get_by_role('button',name=s,exact=True).click()
    def enter(s):
        page.fill('#query',s)
        page.press('#query','Enter')
    assert not errors,errors
    assert '云帆出行' in txt('note'), txt('note')
    if len(sys.argv)>2:
        page.screenshot(path=sys.argv[2],full_page=True,animations="disabled")
    press("换成最快的")
    assert '青禾出行' in txt('note')
    press("选第二个")
    assert '已选' in txt('rows')
    press("改去北京西站")
    assert '北京西站' in txt('slots') and '已选' not in txt('rows')
    press("算了")
    enter("换成最快的")
    assert txt('code')=='CLARIFY'
    enter('帮我打辆车')
    press("从北邮西门出发")
    press("去北京南站")
    assert txt('code')=='BOOK_RIDE' and '需另行确认' in txt('limit')
    enter("不要打开微信")
    assert txt("code")=='NEGATED'
    enter("<img src=x onerror=alert(1)>")
    assert not page.locator('img').count()
    page.set_viewport_size({"width":390,"height":844})
    for label in ['外卖偏好','条件闹钟','补充信息','否定指令','打开应用','普通问答','打车比价']:
        press(label)
        assert page.evaluate("document.documentElement.scrollWidth<=innerWidth"),label
    press("清空上下文")
    assert page.locator('#output').is_hidden()
    assert not errors and not network,(errors,network)
    print("Desktop, narrow viewport and offline interactions passed.")
    if '--parity' in sys.argv:
        count=0
        cases=json.loads(corpus.read_text(encoding='utf8'))
        for case in cases:
            page.evaluate('() => {resetLab()}')
            for expected in case:
                text=expected.pop('input')
                actual=page.evaluate('s => readTask(s)',text)
                for key,value in expected.items():
                    assert actual[key]==value,(text,key,value,actual[key])
                count+=1
        print('Kotlin JS and JVM match:',len(cases),'scenarios,',count,'turns')
    browser.close()
