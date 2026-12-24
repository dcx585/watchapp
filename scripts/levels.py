#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""levels.py — 自选价位自动计算与过时检测

用法:
  python3 levels.py refresh    # 计算 MA/波段/年内高低点，回填 watchlist.json

规则（经用户确认的红线）:
  - 手工价位（无 auto 标记）永不覆盖，只做过时标记
  - 自动价位每盘后重算替换
  - 过时判定: 连续3日收于 down 价下方 / up 价上方，或偏离现价超30% → 标 stale 不删除
  - 数据源: 新浪日K（指数/ETF 通用，实测 2026-12-24）
"""
import json, os, re, shutil, subprocess, sys
from datetime import datetime, timezone, timedelta

BASE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
WL_PATH = os.path.join(BASE, 'data', 'watchlist.json')
TZ = timezone(timedelta(hours=8))


def _curl(url):
    r = subprocess.run(['curl', '-s', '-m', '15', url,
                        '-H', 'Referer: https://finance.sina.com.cn'],
                       capture_output=True, text=True)
    return r.stdout


def kline(symbol, datalen=250):
    """日K列表 [{day,open,high,low,close,volume}]，拿不到返回 []"""
    url = ('https://quotes.sina.cn/cn/api/jsonp_v2.php/x/CN_MarketDataService.getKLineData'
           f'?symbol={symbol}&scale=240&ma=no&datalen={datalen}')
    out = _curl(url)
    m = re.search(r'\((\[.*\])\)', out, re.S)
    if not m:
        return []
    try:
        return json.loads(m.group(1))
    except Exception:
        return []


def _rnd(v):
    return round(v, 3) if v < 10 else round(v, 1)


def compute(symbol):
    """返回 (levels草案, closes列表, err)"""
    ks = kline(symbol)
    if len(ks) < 15:
        return None, [], f'K线不足({len(ks)}根)'
    closes = [float(k['close']) for k in ks]
    highs = [float(k['high']) for k in ks]
    lows = [float(k['low']) for k in ks]
    price = closes[-1]
    n60 = min(60, len(closes))
    ma60 = sum(closes[-n60:]) / n60
    sw_low, sw_high = min(lows[-10:]), max(highs[-10:])
    y_low, y_high = min(lows), max(highs)
    lv = []
    if price < ma60:
        lv.append({'label': 'MA60收复(自动)', 'price': _rnd(ma60), 'side': 'up', 'auto': True})
    else:
        lv.append({'label': 'MA60破位(自动)', 'price': _rnd(ma60), 'side': 'down', 'auto': True})
    lv.append({'label': '10日低(自动)', 'price': _rnd(sw_low), 'side': 'down', 'auto': True})
    lv.append({'label': '10日高(自动)', 'price': _rnd(sw_high), 'side': 'up', 'auto': True})
    if price > y_low * 1.03:
        lv.append({'label': '年内低(自动)', 'price': _rnd(y_low), 'side': 'down', 'auto': True})
    return lv, closes, None


def stale_check(levels, closes, price):
    """对非 auto 价位做过时标记，返回被标记的数量"""
    marked = 0
    recent = closes[-3:] if len(closes) >= 3 else closes
    for l in levels:
        if l.get('auto'):
            continue
        p, s = l.get('price'), l.get('side')
        if not p or not s:
            continue
        if s == 'down' and all(c < p for c in recent):
            l['stale'] = True
            l['stale_reason'] = f'连续{len(recent)}日收于{p}下方'
            marked += 1
        elif s == 'up' and all(c > p for c in recent):
            l['stale'] = True
            l['stale_reason'] = f'连续{len(recent)}日收于{p}上方'
            marked += 1
        elif abs(price - p) / price > 0.30:
            l['stale'] = True
            l['stale_reason'] = '偏离现价超30%'
            marked += 1
        else:
            l.pop('stale', None)
            l.pop('stale_reason', None)
    return marked


def refresh():
    with open(WL_PATH, encoding='utf-8') as fh:
        wl = json.load(fh)
    summary = []
    for item in wl.get('items', []):
        code = item['code']
        lv, closes, err = compute(code)
        if err:
            summary.append(f'{item["name"]}: 跳过（{err}）')
            continue
        price = closes[-1]
        # 过时标记（手工价）
        staled = stale_check(item.get('levels', []), closes, price)
        # 替换自动价
        manual = [l for l in item.get('levels', []) if not l.get('auto')]
        item['levels'] = manual + lv
        summary.append(f'{item["name"]}: 自动价位{len(lv)}条(现价{price})'
                       + (f'，手工价过时{staled}条' if staled else ''))
    wl['updated'] = now_bj().strftime('%Y-%m-%d')
    wl['levels_auto_refreshed'] = wl['updated']
    shutil.copy(WL_PATH, WL_PATH + '.bak')
    with open(WL_PATH, 'w', encoding='utf-8') as fh:
        json.dump(wl, fh, ensure_ascii=False, indent=1)
    return summary


def now_bj():
    return datetime.now(TZ)


if __name__ == '__main__':
    if len(sys.argv) < 2 or sys.argv[1] != 'refresh':
        print('用法: levels.py refresh')
        sys.exit(1)
    for line in refresh():
        print(line)
