"""Headless UI regression checks; all API calls are intercepted with fixtures."""
import argparse
import json
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Thread
from playwright.sync_api import sync_playwright

parser = argparse.ArgumentParser()
parser.add_argument('--browser')
parser.add_argument('--screenshots', type=Path, required=True)
args = parser.parse_args()
assets = Path(__file__).resolve().parents[1] / 'src/plugins/webadmin/src/main/resources/webadmin'
args.screenshots.mkdir(parents=True, exist_ok=True)
server = ThreadingHTTPServer(('127.0.0.1', 0), partial(SimpleHTTPRequestHandler, directory=str(assets)))
Thread(target=server.serve_forever, daemon=True).start()
try:
    with sync_playwright() as p:
        browser = p.chromium.launch(**({'executable_path': args.browser} if args.browser else {}))
        page = browser.new_page(viewport={'width': 1920, 'height': 1080})
        errors, writes = [], []
        page.on('pageerror', lambda error: errors.append(str(error)))

        def api(route):
            url = route.request.url
            if url.endswith('/session'):
                route.fulfill(status=401, content_type='application/json', body='{}')
            elif url.endswith('/dupe2/scoring'):
                if route.request.method == 'PUT':
                    writes.append(route.request.post_data_json)
                    route.fulfill(content_type='application/json', body=json.dumps({'version': 'v2'}))
                else:
                    route.fulfill(content_type='application/json', body=json.dumps({
                        'version': 'v1', 'rules': [{'regex': '(?i)FRENCH', 'points': 120}]}))
            else:
                assert route.request.method == 'GET', 'Unexpected mutation during fixture test'
                route.fulfill(content_type='application/json', body='[]')

        page.route('**/api/**', api)
        page.goto(f'http://127.0.0.1:{server.server_port}/')
        page.wait_for_function("!document.querySelector('#loginView').hidden")
        page.evaluate('''() => {
          state.csrf='fixture'; state.username='siteop'; state.dupeJob='fixture';
          document.querySelector('#loginView').hidden=true;
          document.querySelector('#appView').hidden=false;
          selectView('dupe2');
          state.dupePaths=[
            {key:'show.s01e01',path:'/ARCHIVES/TV/Show.Name.S01E01.MULTI.1080p.WEB.H264-GRP',status:'KEEP',score:400,eligible:false,completionPercent:100,sizeBytes:5368709120},
            {key:'show.s01e01',path:'/TV/Show.Name.S01E01.FRENCH.720p.WEB.H264-GRP',status:'Can delete',score:220,eligible:true,completionPercent:100,sizeBytes:1073741824},
            {key:'show.s01e02',path:'/TV/Show.Name.S01E02.FRENCH.720p.WEB.H264-GRP',status:'UNKNOWN',score:120,eligible:false},
            {key:'show.s01e03',path:'/TV/Show.Name.S01E03.FRENCH.720p.WEB.H264-GRP',status:'NOT COMPLETED',score:120,eligible:false,completionPercent:50}
          ]; renderDupes();
        }''')
        page.locator('#dupeRows input').first.check()
        page.locator('#dupeFilterStatus').select_option('Can delete')
        assert page.evaluate('state.dupeSelected.size') == 0
        assert page.locator('#dupeRows input').count() == 1
        page.locator('#dupeFilterMin').fill('300')
        assert page.locator('#dupeRows input').count() == 0
        page.locator('#resetDupeFilters').click()
        assert page.locator('#dupeRows input').count() == 4
        page.locator('#dupeFilterText').fill('s01e02')
        page.locator('#selectUnknown').click()
        assert page.evaluate('state.dupeSelected.size') == 1
        page.locator('#resetDupeFilters').click()
        assert page.evaluate('state.dupeSelected.size') == 0
        page.locator('#dupeFilterMax').fill('120')
        assert page.locator('#dupeRows input').count() == 2
        page.locator('#resetDupeFilters').click()

        page.locator('#dupeScoring summary').click()
        page.wait_for_selector('.dupe-score-regex')
        page.locator('.dupe-score-points').fill('150')
        page.locator('#addDupeScore').click()
        page.locator('.dupe-score-regex').last.fill('(?i)2160P')
        page.locator('.dupe-score-points').last.fill('300')
        page.locator('#saveDupeScores').click()
        page.wait_for_function("document.querySelector('#confirmDialog').open")
        assert 'AutoFreeSpace' in page.locator('#confirmText').inner_text()
        page.locator('#confirmDialog button[value=confirm]').click()
        page.wait_for_function("document.querySelector('#dupeScoringStatus').textContent.includes('Saved')")
        assert writes == [{'rules': [{'regex': '(?i)FRENCH', 'points': 150}, {'regex': '(?i)2160P', 'points': 300}],
                           'version': 'v1', 'confirm': 'save-shared-scoring'}]
        page.locator('.dupe-score-rule button').last.click()
        assert page.locator('.dupe-score-rule').count() == 1
        for name, width, height in [('desktop',1440,1000), ('mobile',390,844)]:
            page.set_viewport_size({'width':width,'height':height})
            assert page.evaluate('document.documentElement.scrollWidth <= window.innerWidth')
            page.locator('#dupeScoring').scroll_into_view_if_needed()
            page.screenshot(path=str(args.screenshots / f'dupe-scoring-{name}.png'))
        page.set_viewport_size({'width':1920,'height':1080})
        page.locator('#dupeScoring summary').click()
        page.evaluate('''() => {
          state.dupePaths = Array.from({length:29}, (_,i) => ({
            key:'example.movie.'+i, path:'/ARCHIVES/MOVIES/MULTI/1080P/Example.Movie.'+i+'.2026.REMASTERED.MULTI.TRUEFRENCH.1080p.BluRay.x264-EXAMPLE',
            status:'Can delete', score:300, eligible:true
          }));
          state.dupeSelected=new Set(state.dupePaths.map(item=>item.path)); renderDupes();
        }''')
        page.locator('#deleteDupes').click()
        page.wait_for_function("document.querySelector('#confirmDialog').open")
        assert page.locator('#confirmDialog').bounding_box()['width'] >= 1500
        assert 'Example.Movie.28.' in page.locator('#confirmText').inner_text()
        assert page.evaluate("document.querySelector('#confirmText').scrollHeight > document.querySelector('#confirmText').clientHeight")
        for name, width, height in [('wide',1920,1080), ('desktop',1440,1000), ('mobile',390,844)]:
            page.set_viewport_size({'width':width,'height':height})
            assert page.evaluate('document.documentElement.scrollWidth <= window.innerWidth')
            bounds = page.locator('#confirmDialog').bounding_box()
            assert bounds['x'] >= 0 and bounds['x'] + bounds['width'] <= width
            page.screenshot(path=str(args.screenshots / f'dupe-review-{name}.png'))
        page.locator('#confirmDialog button[value=cancel]').click()
        assert not errors, errors
        browser.close()
        print('PASS: filters, selection safety, scoring edits/confirmation, viewport-wide dialog, desktop/mobile. No deletion executed.')
finally:
    server.shutdown()
    server.server_close()
