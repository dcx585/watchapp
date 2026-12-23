#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""fetch_common.py — 行情抓取公共层（看盘工具数据引擎）

口径红线（2026-12-23 教训）：
  - 期货昨结算 = (涨停[9] + 跌停[10]) / 2
  - 现货现价/收盘 = 指数第3字段 f[3]（不是 f[2] 开盘！）
  - 期货 OI = f[6]，昨 OI = f[15]
  - 任何拿不到的字段 → None，绝不返回旧值
"""
import json, os, re, subprocess
from datetime import datetime, timezone, timedelta

TZ = timezone(timedelta(hours=8))
UA_SINA = '-H "Referer: https://finance.sina.com.cn"'

DATA_DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), 'data')


def now_bj():
    return datetime.now(TZ)


def _curl(url, extra=''):
    cmd = f'curl -s -m 10 "{url}" {extra}'
    r = subprocess.run(cmd, shell=True, capture_output=True)
    try:
        return r.stdout.decode('utf-8')
    except UnicodeDecodeError:
        return r.stdout.decode('gbk', errors='replace')


def _sina_batch(codes):
    """返回 {code: fields[]}，GBK 已转 UTF-8"""
    if not codes:
        return {}
    url = 'https://hq.sinajs.cn/list=' + ','.join(codes)
    raw = _curl(url, UA_SINA)
    out = {}
    for line in raw.split(';'):
        m = re.match(r'\s*var hq_str_(\w+)="([^"]*)"', line)
        if m and m.group(2):
            out[m.group(1)] = m.group(2).split(',')
    return out


def index_snapshot():
    """8大指数 → {code: {name, close昨收, price, high, low, pct}}"""
    codes = ['sh000001', 'sz399001', 'sz399006', 'sh000688',
             'sh000016', 'sh000300', 'sh000905', 'sh000852']
    d = _sina_batch(codes)
    res = {}
    for c in codes:
        f = d.get(c)
        if not f or len(f) < 6 or not f[3]:
            res[c] = {'status': '缺失'}
            continue
        try:
            prev, cur = float(f[2]), float(f[3])
            res[c] = {'name': f[0], 'open': float(f[1]), 'prev': prev,
                      'price': cur, 'high': float(f[4]), 'low': float(f[5]),
                      'pct': round((cur - prev) / prev * 100, 2),
                      'status': 'ok', 'time': f[31] if len(f) > 31 else ''}
        except Exception:
            res[c] = {'status': '缺失'}
    return res


FUT_KEY = {'IF': 'sh000300', 'IH': 'sh000016', 'IC': 'sh000905', 'IM': 'sh000852'}


def futures_snapshot():
    """期指主力连续 → 基差正确口径"""
    codes = ['nf_%s0' % p for p in FUT_KEY]
    d = _sina_batch(codes)
    idx = index_snapshot()
    res = {}
    for p, spot_code in FUT_KEY.items():
        f = d.get('nf_%s0' % p)
        if not f or len(f) < 16 or not f[3] or f[9] in ('0.000', ''):
            res[p] = {'status': '缺失'}
            continue
        try:
            close = float(f[3])
            presettle = (float(f[9]) + float(f[10])) / 2
            oi = float(f[6]); pre_oi = float(f[15])
            spot = idx.get(spot_code, {})
            price = spot.get('price')
            rec = {'close': close, 'chg_settle': round(close - presettle, 1),
                   'oi': oi, 'd_oi': round(oi - pre_oi), 'status': 'ok'}
            if price:
                b = close - price
                rec['spot'] = price
                rec['basis'] = round(b, 1)
                rec['basis_pct'] = round(b / price * 100, 2)
            else:
                rec['basis_pct'] = None
            res[p] = rec
        except Exception:
            res[p] = {'status': '缺失'}
    return res


def treasury_futures():
    d = _sina_batch(['nf_T0', 'nf_TL0', 'nf_TS0', 'nf_TF0'])
    res = {}
    for p in ('TS', 'TF', 'T', 'TL'):
        f = d.get('nf_%s0' % p)
        if not f or len(f) < 16 or f[9] in ('0.000', ''):
            res[p] = {'status': '缺失'}; continue
        try:
            close = float(f[3]); presettle = (float(f[9]) + float(f[10])) / 2
            res[p] = {'close': close, 'chg_settle': round(close - presettle, 3),
                      'd_oi': round(float(f[6]) - float(f[15])), 'status': 'ok'}
        except Exception:
            res[p] = {'status': '缺失'}
    return res


def commodities():
    codes = ['nf_AU0', 'nf_AG0', 'nf_CU0', 'nf_SC0', 'nf_RB0', 'nf_I0']
    d = _sina_batch(codes)
    res = {}
    for c in codes:
        f = d.get(c)
        if not f or len(f) < 10:
            res[c] = {'status': '缺失'}; continue
        try:
            name = f[0]; cur = float(f[8]); pres = float(f[9])
            res[c] = {'name': name, 'pct': round((cur - pres) / pres * 100, 2), 'status': 'ok'}
        except Exception:
            res[c] = {'status': '缺失'}
    # 外盘
    d2 = _sina_batch(['hf_XAU', 'hf_CAD', 'hf_OIL'])
    extra = {'hf_XAU': '伦金', 'hf_CAD': '伦铜', 'hf_OIL': '布油'}
    for c, nm in extra.items():
        f = d2.get(c)
        if not f:
            res[c] = {'status': '缺失'}; continue
        try:
            res[c] = {'name': nm, 'close': float(f[0]), 'prev_close': float(f[7]),
                      'pct': round((float(f[0]) - float(f[8])) / float(f[8]) * 100, 2)
                      if float(f[8]) else None, 'status': 'ok'}
        except Exception:
            res[c] = {'status': '缺失'}
    return res


def load_watchlist():
    p = os.path.join(DATA_DIR, 'watchlist.json')
    with open(p) as fh:
        return json.load(fh)


def load_state():
    p = os.path.join(DATA_DIR, 'state.json')
    if os.path.exists(p):
        with open(p) as fh:
            return json.load(fh)
    return {'fired': {}, 'prev_close_basis': {}}


def save_state(st):
    p = os.path.join(DATA_DIR, 'state.json')
    with open(p, 'w') as fh:
        json.dump(st, fh, ensure_ascii=False, indent=1)


def in_trading_hours(dt=None):
    dt = dt or now_bj()
    if dt.weekday() >= 5:
        return False
    hm = dt.hour * 100 + dt.minute
    return (930 <= hm <= 1130) or (1300 <= hm <= 1500)


def notify(title, body):
    subprocess.run(['android-notification', 'send', '--title', title, '--body', body],
                   capture_output=True, text=True)
