"""Offline browser checks. Run after :app:offlineDemo with Playwright and Chromium installed."""
from pathlib import Path
from playwright.sync_api import sync_playwright
import sys

page_file = Path(__file__).resolve().parents[1] / "app/build/reports/demo/index.html"
if len(sys.argv)>1:
    page_file = Path(sys.argv[1]).resolve()
with sync_playwright() as api:
    browser = api.chromium.launch()
    page = browser.new_page(viewport={"width":1200, "height":820},offline=True)
    errors, external = [], []
    page.on('pageerror', lambda error: errors.append(str(error)))
    page.on('request', lambda request: external.append(request.url) if not request.url.startswith('file:') else None)
    page.goto(page_file.as_uri())
    page.set_default_timeout(12000)
    def click(id):
        page.locator('#'+id).click()
    def value(id):
        return page.locator('#'+id).inner_text()
    def steps(n):
        for _ in range(n):
            click('step')
    click('run')
    page.wait_for_timeout(750)
    click('run')
    frozen=value('count')
    page.wait_for_timeout(750)
    assert frozen==value('count') and value('badge')=='已暂停'
    click('cancel')
    assert value('badge')=='已取消'
    click('reset')
    steps(10)
    assert '18.60' in page.locator('.winner').inner_text() and value('badge')=='待确认'
    if len(sys.argv)>2:
        assert page.locator("#bar").evaluate("el => el.style.width")=="100%"
        page.screenshot(path=sys.argv[2],full_page=True,animations="disabled")
    click('run')
    assert '未下单' in value('title')
    click('FAST')
    click('run')
    page.wait_for_selector('.winner',timeout=9500)
    assert '21.80' in page.locator('.winner').inner_text()
    click('cancel')
    assert page.locator('.winner').count()==0
    page.set_viewport_size({"width":390,"height":844})
    for scene in ['RIDE','MEAL']:
        click(scene)
        for pref in ['LOW','FAST']:
            click(pref)
            for mode,n in [('normal',10),('deny',6),('noImage',10)]:
                page.select_option('#mode',mode)
                steps(n)
                assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
                if mode=='normal':
                    price={'RIDE':['18.60','21.80'],'MEAL':['19.90','24.90']}[scene][pref=='FAST']
                    assert price in page.locator('.winner').inner_text()
                    click('run')
                    assert value('badge')=='已确认'
                else:
                    assert value('badge')=='已拦截' and page.locator('.winner').count()==0
    click('OPEN')
    steps(1)
    assert value('badge')=='已完成'
    page.select_option('#mode','deny')
    steps(1)
    assert value('badge')=='已拦截'
    assert not errors and not external,(errors,external)
    browser.close()
    print("Desktop and mobile pages passed. No external requests.")
