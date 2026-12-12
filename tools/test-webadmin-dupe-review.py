"""Headless UI regression checks; all API calls are intercepted with fixtures."""
import argparse
import json
import re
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
        errors, writes, web_jobs, scan_requests, scan_jobs = [], [], [], [], []
        page.on('pageerror', lambda error: (errors.append(str(error)), print('PAGE ERROR:', error)))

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
            elif url.endswith('/dupe2') and route.request.method == 'POST':
                request = route.request.post_data_json
                if request['action'] == 'scan':
                    scan_requests.append(request)
                    scan_jobs.append({'id':'cache-fixture', 'command':'DUPE2 scan /SECTION', 'state':'completed',
                        'dupeResults':[{'key':'example.movie','path':'/SECTION/Example.Movie-GRP', 'status':'KEEP',
                                        'score':120,'eligible':False,'completionPercent':100}], 'output':[],
                        'cache':{'hit':not request.get('refresh',False), 'refreshedAt':1790000000000,
                                 'stale':not request.get('refresh',False), 'backgroundEnabled':True}})
                    route.fulfill(content_type='application/json', body=json.dumps({'id':'cache-fixture'}))
                    return
                assert request['action'] == 'rescore'
                rows = page.evaluate('state.dupePaths')
                for row in rows:
                    row['webScore'] = sum(rule['points'] for rule in request['rules']
                                          if re.search(rule['regex'], row['path'].rsplit('/',1)[-1], re.I))
                web_jobs.append({'id':'web-fixture', 'command':'DUPE2 Web scoring', 'state':'completed',
                                 'dupeResults':rows, 'output':[], 'webScoringRules':request['rules']})
                route.fulfill(content_type='application/json', body=json.dumps({'id':'web-fixture'}))
            elif url.endswith('/jobs/web-fixture'):
                route.fulfill(content_type='application/json', body=json.dumps(web_jobs[-1]))
            elif url.endswith('/jobs/cache-fixture'):
                route.fulfill(content_type='application/json', body=json.dumps(scan_jobs[-1]))
            elif '/dupe2/cache?' in url:
                route.fulfill(content_type='application/json', body=json.dumps({'refreshedAt':1790000000000,
                    'stale':True,'backgroundEnabled':True, 'refreshState':'running',
                    'progress':{'phase':'Scanning VFS index','completed':1000}}))
            else:
                assert route.request.method == 'GET', 'Unexpected mutation during fixture test'
                route.fulfill(content_type='application/json', body='[]')

        page.route('**/api/**', api)
        page.goto(f'http://127.0.0.1:{server.server_port}/')
        page.wait_for_function("!document.querySelector('#loginView').hidden")
        assert page.locator('link[rel=icon]').get_attribute('href').startswith('/favicon.svg?')
        assert page.evaluate('''async () => {
          const icon = new Image(); icon.src=document.querySelector('link[rel=icon]').href;
          await icon.decode();
          const canvas=document.createElement('canvas'); canvas.width=32; canvas.height=32;
          const ctx=canvas.getContext('2d'); ctx.drawImage(icon,0,0,32,32);
          const data=ctx.getImageData(0,0,32,32).data;
          let green=0,white=0;
          for(let i=0;i<data.length;i+=4) {
            if(data[i+3]>0 && data[i+1]>data[i] && data[i+1]>data[i+2]) green++;
            if(data[i]>240 && data[i+1]>240 && data[i+2]>240 && data[i+3]>0) white++;
          }
          return green>300 && white>40;
        }'''), 'Favicon must render the green and white DrFTPD mark'
        page.evaluate('''() => {
          state.csrf='fixture'; state.username='siteop'; state.dupeJob='fixture';
          document.querySelector('#loginView').hidden=true;
          document.querySelector('#appView').hidden=false;
          selectView('dupe2');
          state.dupePaths=[
            {key:'show.s01e01',path:'/ARCHIVES/TV/Show.Name.S01E01.MULTI.1080p.WEB.H264-GRP',status:'KEEP',score:400,eligible:false,completionPercent:100,sizeBytes:5368709120,addedAt:1790000000000},
            {key:'show.s01e01',path:'/TV/Show.Name.S01E01.FRENCH.720p.WEB.H264-GRP',status:'Can delete',score:220,eligible:true,completionPercent:100,sizeBytes:1073741824},
            {key:'show.s01e02',path:'/TV/Show.Name.S01E02.FRENCH.720p.WEB.H264-GRP',status:'UNKNOWN',score:120,eligible:false},
            {key:'show.s01e03',path:'/TV/Show.Name.S01E03.FRENCH.720p.WEB.H264-GRP',status:'NOT COMPLETED',score:120,eligible:false,completionPercent:50}
          ]; renderDupes();
        }''')
        assert page.locator('#dupeRows .dupe-added').first.inner_text() != 'Unknown'
        assert page.locator('#dupeRows .dupe-added').nth(1).inner_text() == 'Unknown'
        assert page.locator('#dupeRows .dupe-group td').first.get_attribute('colspan') == '7'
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
        page.locator('input[name=dupeScoringScope][value=shared]').check()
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
        page.locator('input[name=dupeScoringScope][value=web]').check()
        page.locator('#saveDupeScores').click()
        page.wait_for_function("!state.dupeBusy && document.querySelector('#dupeScoreHeading').textContent === 'Web score'")
        assert len(writes) == 1, 'Web-only scoring must not write shared config'
        assert len(web_jobs) == 1
        assert page.locator('#dupeScoreHeading').text_content() == 'Web score'
        keep = page.locator('#dupeRows tr').filter(has_text='KEEP')
        assert keep.count() == 1
        page.locator('#dupeFilterMin').fill('100')
        assert page.locator('#dupeRows input').count() == 3
        page.locator('#resetDupeFilters').click()
        assert page.locator('#dupeScoreHeading').text_content() == 'Shared score'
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
        page.evaluate('''() => {
          state.dupeBusy=true; renderDupes();
          state.dupeActivity={submittedAt:performance.now()-5000, receivedAt:performance.now(), interrupted:false,
            job:{state:'running', elapsedMs:5000, serverTime:100000,
              progress:{phase:'Scanning VFS index',completed:1000,total:null,current:'/SECTION',updatedAt:100000}}};
          document.querySelector('#dupeStatus').textContent='running'; renderDupeActivity();
        }''')
        assert page.locator('#dupeProgress').get_attribute('value') is None
        assert '1000 processed' in page.locator('#dupePhase').inner_text()
        page.evaluate('''() => {
          state.dupeActivity.job.progress={phase:'Waiting for SITE WIPE reply',completed:5,total:20,current:'/SECTION/Example-GRP',updatedAt:99000};
          renderDupeActivity();
        }''')
        assert page.locator('#dupeProgress').get_attribute('value') == '5'
        assert page.locator('#dupeProgress').get_attribute('max') == '20'
        assert '5/20' in page.locator('#dupePhase').inner_text()
        for name, width, height in [('desktop',1440,1000), ('mobile',390,844)]:
            page.set_viewport_size({'width':width,'height':height})
            page.locator('#dupeStatus').scroll_into_view_if_needed()
            assert page.evaluate('document.documentElement.scrollWidth <= window.innerWidth')
            page.screenshot(path=str(args.screenshots / f'dupe-progress-{name}.png'))
        page.evaluate('''() => { state.dupeActivity.receivedAt=performance.now()-20000; renderDupeActivity(); }''')
        assert 'Waiting for server response' in page.locator('#dupeHeartbeat').inner_text()
        page.evaluate('''() => { state.dupeActivity.job.state='failed'; renderDupeActivity(); }''')
        assert page.locator('#dupeHeartbeat').is_hidden()
        assert page.locator('#dupeProgress').get_attribute('value') == '5'
        page.evaluate('''() => { state.dupeActivity.job.state='completed'; state.dupeActivity.job.progress=null; renderDupeActivity(); }''')
        assert page.locator('#dupeProgress').get_attribute('value') == '100'
        page.evaluate('clearDupeActivity()')
        assert page.locator('#dupeProgress').is_hidden()
        page.evaluate('state.dupeBusy=false; renderDupes()')
        page.locator('#dupePath').fill('/SECTION')
        page.locator('#scanDupe').click()
        page.wait_for_function("!state.dupeBusy && state.dupeJob === 'cache-fixture'")
        assert 'Outdated' in page.locator('#dupeCacheStatus').inner_text()
        assert not scan_requests[-1].get('refresh', False)
        page.evaluate('pollDupeCache()')
        page.wait_for_function("document.querySelector('#dupeCacheStatus').textContent.includes('Background refresh running')")
        assert 'Scanning VFS index' in page.locator('#dupeCacheStatus').inner_text()
        page.evaluate("showDupeCache({refreshedAt:1790000000001,stale:false,backgroundEnabled:true})")
        assert 'New results available' in page.locator('#dupeCacheStatus').inner_text()
        assert 'Outdated' in page.locator('#dupeCacheStatus').inner_text()
        page.locator('#refreshDupe').click()
        page.wait_for_function("!state.dupeBusy && document.querySelector('#dupeCacheStatus').textContent.includes('Current')")
        assert scan_requests[-1]['refresh'] is True
        for name, width, height in [('desktop',1440,1000), ('mobile',390,844)]:
            page.set_viewport_size({'width':width,'height':height})
            page.locator('#dupeStatus').scroll_into_view_if_needed()
            assert page.evaluate('document.documentElement.scrollWidth <= window.innerWidth')
            page.screenshot(path=str(args.screenshots / f'dupe-cache-{name}.png'))
        page.evaluate('clearTimeout(state.dupeCacheTimer); state.dupeCache=null')
        assert not errors, errors
        browser.close()
        print('PASS: persistent-cache display/refresh controls, progress/activity/counters/stale-response/terminal states, scoring/date/filter regression and desktop/mobile layouts. No deletion executed.')
finally:
    server.shutdown()
    server.server_close()
