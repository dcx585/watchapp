#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""export_html.py — 把 live.json / watchlist.json / records 摘要嵌入 index_data.js

浏览器端 minis:// 环境对子资源 fetch 不可靠，改为构建期数据内联。
每次脚本跑完数据更新后，重新执行本命令刷新 index.html 里的数据块。
"""
import json, os, re

BASE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DATA = os.path.join(BASE, 'data')

live = watchlist = idx = rec = None
try:
    with open(os.path.join(DATA, 'live.json')) as f:
        live = json.load(f)
except Exception:
    pass
try:
    with open(os.path.join(DATA, 'watchlist.json')) as f:
        watchlist = json.load(f)
except Exception:
    pass
try:
    with open(os.path.join(DATA, 'records', 'index.json')) as f:
        idx = json.load(f)
except Exception:
    pass
latest = None
if idx:
    latest = idx[-1]['date']
    rp = os.path.join(RECS := os.path.join(DATA, 'records'), latest + '.json')
    if os.path.exists(rp):
        with open(rp) as f:
            curRec = json.load(f)
        # 精简详情，避免 HTML 过大
        curRec['margin_telegram'] = (curRec.get('margin_telegram') or '')[:200]
        curRec['lianban_telegram'] = (curRec.get('lianban_telegram') or '')[:200]
        curRec['shouping_telegram'] = (curRec.get('shouping_telegram') or '')[:200]
        curRec['nanxiang_telegram'] = (curRec.get('nanxiang_telegram') or '')[:200]
        latest = curRec

html_path = os.path.join(BASE, 'index.html')
with open(html_path, encoding='utf-8') as f:
    html = f.read()

payload = json.dumps({'live': live, 'wl': watchlist, 'idx': idx, 'record': latest},
                     ensure_ascii=False)
block = '<script id="embedded-data" type="application/json">%s</script>' % payload
if '<script id="embedded-data"' in html:
    html = re.sub(r'<script id="embedded-data" type="application/json">.*?</script>',
                  block, html, flags=re.S)
else:
    html = html.replace('<script>', block + '\n<script>', 1)
with open(html_path, 'w', encoding='utf-8') as f:
    f.write(html)
print('embedded', len(payload), 'bytes for', date if (date := latest and latest.get('date')) else 'no record')
