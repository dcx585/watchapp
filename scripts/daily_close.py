#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""daily_close.py — 盘后采集，生成 records/YYYY-MM-DD.json（工作日15:40+）

缺失就标缺失，绝不用旧值顶替（SC-003）。用法: python3 daily_close.py [YYYY-MM-DD] [--force]
"""
import csv, io, json, os, sys, time
from datetime import datetime, timezone, timedelta
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from fetch_common import (index_snapshot, futures_snapshot, treasury_futures,
                          commodities, notify, now_bj, DATA_DIR, _curl)
import cls as cls_mod

TZ = timezone(timedelta(hours=8))
RECS = os.path.join(DATA_DIR, 'records')


def cl_today():
    """当日财联社电报 (title/content, ts)"""
    items, lt = [], ''
    for _ in range(15):
        try:
            batch = cls_mod.items(lt, 30)
        except Exception:
            break
        if not batch:
            break
        items.extend(batch)
        lt = batch[-1]['ctime']
    t0 = int(datetime.now(TZ).replace(hour=0, minute=0, second=0).timestamp())
    return [(x.get('content') or x.get('title', ''), x['ctime'])
            for x in items if x['ctime'] >= t0]


def find_one(telegrams, *keys):
    for txt, ts in telegrams:
        if txt and all(k in txt for k in keys):
            return txt[:600]
    return None


def etf_shares_sse(date):
    """上交所份额；当日(T+1发布)无数据自动回退前一交易日并标注"""
    import subprocess
    from datetime import timedelta
    result = {'status': '缺失'}
    d = datetime.strptime(date, '%Y-%m-%d')
    for attempt in range(4):
        ds = d.strftime('%Y-%m-%d')
        url = ('http://query.sse.com.cn/commonQuery.do?isPagination=true&pageHelp.pageSize=100'
               '&pageHelp.pageNo=1&sqlId=COMMON_SSE_ZQPZ_ETFZL_XXPL_ETFGM_SEARCH_L&STAT_DATE=' + ds)
        out = subprocess.run(
            ['curl', '-s', '-m', '12', url, '-H', 'Referer: http://www.sse.com.cn/'],
            capture_output=True, text=True).stdout
        try:
            data = json.loads(out)['result']
        except Exception:
            data = []
        codes = {'510300': '300ETF', '510500': '500ETF', '510050': '50ETF',
                 '588000': '科创50', '588080': '科创板50', '511090': '30年国债'}
        row = {r['SEC_CODE']: float(r['TOT_VOL']) for r in data if r.get('SEC_CODE') in codes}
        if row:
            result = {'status': 'ok', 'date': ds,
                      'actual_date': ds if ds == date else f'{ds}（当日数据T+1，回退至最近可得）',
                      'vol_wan': {codes[c]: row[c] for c in row}}
            break
        d -= timedelta(days=1)
    return result


def ust_10y():
    try:
        url = ('https://home.treasury.gov/resource-center/data-chart-center/interest-rates/'
               'daily-treasury-rates.csv/2026/all?type=daily_treasury_yield_curve'
               '&field_tdr_date_value=2026&page&_format=csv')
        out = _curl(url, '-H "User-Agent: Mozilla/5.0"')
        rows = list(csv.DictReader(io.StringIO(out)))
        last = rows[0]  # CSV 倒序，首行最新
        return {'status': 'ok', 'date': last['Date'],
                'y2': float(last['2 Yr']), 'y10': float(last['10 Yr']),
                'y30': float(last['30 Yr'])}
    except Exception:
        return {'status': '缺失'}


def us_close():
    out = _curl('https://qt.gtimg.cn/q=usDJI,usIXIC,usINX')
    res = {}
    for name, key in (('道琼斯', 'usDJI'), ('纳斯达克', 'usIXIC'), ('标普500', 'usINX')):
        m = None
        import re as _re
        for line in out.split(';'):
            if key in line:
                m = line
        if not m:
            res[name] = {'status': '缺失'}; continue
        f = m.split('~')
        try:
            res[name] = {'close': float(f[3]), 'prev': float(f[4]),
                         'pct': round((float(f[3]) - float(f[4])) / float(f[4]) * 100, 2)}
        except Exception:
            res[name] = {'status': '缺失'}
    return res


def asia_close(telegrams):
    res = {}
    for txt, ts in telegrams:
        import re as _re
        if '日经225指数收' in txt and '日经' not in res:
            m = _re.search(r'日经225指数收(跌|涨)([\d.]+%)，报([\d.]+)点', txt)
            if m: res['日经225'] = {'pct': m.group(1) + m.group(2), 'close': float(m.group(3))}
        if '韩国KOSPI指数收' in txt and 'KOSPI' not in res:
            m = _re.search(r'KOSPI指数收(跌|涨)([\d.]+%)，报([\d.]+)点', txt)
            if m: res['KOSPI'] = {'pct': m.group(1) + m.group(2), 'close': float(m.group(3))}
    res.setdefault('来源', '财联社电报')
    return res


def build_record(date):
    t0 = time.time()
    telegrams = cl_today()
    idx = index_snapshot()
    fut = futures_snapshot()
    tr = treasury_futures()
    comm = commodities()

    margin = find_one(telegrams, '两市融资余额', '截至')
    lianban = find_one(telegrams, '连板股分析')
    shouping = find_one(telegrams, '收评')
    nanxiang = find_one(telegrams, '南向资金')

    rec = {
        'date': date, 'generated': datetime.now(TZ).isoformat(timespec='seconds'),
        'indices': idx,
        'futures': fut,
        'prev_close_basis': _load_state_basis(),
        'treasury_futures': tr,
        'commodities': comm,
        'us': us_close(),
        'ust': ust_10y(),
        'etf_shares': etf_shares_sse(date) if datetime.now(TZ).hour < 16 else etf_shares_sse(date),
        'margin_telegram': margin or '缺失',
        'lianban_telegram': lianban or '缺失',
        'shouping_telegram': shouping or '缺失',
        'nanxiang_telegram': nanxiang or '缺失',
        'asia': asia_close(telegrams),
        'notes': _load_notes(date),
    }
    os.makedirs(RECS, exist_ok=True)
    with open(os.path.join(RECS, date + '.json'), 'w') as fh:
        json.dump(rec, fh, ensure_ascii=False, indent=1)
    # 维护记录索引（供仪表盘列表/聚合）
    idx_path = os.path.join(RECS, 'index.json')
    idx = []
    if os.path.exists(idx_path):
        with open(idx_path) as fh:
            idx = json.load(fh)
    entry = {'date': date,
             'kc50_pct': rec['indices'].get('sh000688', {}).get('pct'),
             'im_basis': rec['futures'].get('IM', {}).get('basis_pct'),
             'im_doi': rec['futures'].get('IM', {}).get('d_oi'),
             'notes': len(rec['notes'])}
    idx = [e for e in idx if e['date'] != date] + [entry]
    idx.sort(key=lambda x: x['date'])
    with open(idx_path, 'w') as fh:
        json.dump(idx, fh, ensure_ascii=False, indent=1)
    return rec, round(time.time() - t0)


def _load_state_basis():
    p = os.path.join(DATA_DIR, 'state.json')
    if os.path.exists(p):
        with open(p) as fh:
            return json.load(fh).get('prev_close_basis', {})
    return {}


def _load_notes(date):
    p = os.path.join(RECS, date + '.json')
    if os.path.exists(p):
        with open(p) as fh:
            return json.load(fh).get('notes', [])
    return []


def main():
    date = sys.argv[1] if len(sys.argv) > 1 and not sys.argv[1].startswith('--') \
        else now_bj().strftime('%Y-%m-%d')
    rec, secs = build_record(date)
    missing = []
    for p in ('IM', 'IC'):
        if rec['futures'].get(p, {}).get('status') != 'ok':
            missing.append(p + '基差')
    if rec['etf_shares'].get('status') != 'ok':
        missing.append('ETF份额')
    body = f"科创50 {rec['indices'].get('sh000688', {}).get('pct', '?')}% | " + \
           ('缺失:' + ','.join(missing) if missing else '数据齐全')
    notify('盘后记录 ' + date, body)
    # 价位自动刷新 + 仪表盘数据重嵌入
    try:
        lv_out = subprocess.run([sys.executable, os.path.join(os.path.dirname(os.path.abspath(__file__)), 'levels.py'), 'refresh'],
                                capture_output=True, text=True, timeout=120).stdout
        print(lv_out.strip())
    except Exception as e:
        print('levels refresh err:', e)
    try:
        subprocess.run([sys.executable, os.path.join(os.path.dirname(os.path.abspath(__file__)), 'export_html.py')],
                       capture_output=True, text=True, timeout=60)
        print('dashboard exported')
    except Exception as e:
        print('export err:', e)
    print(f"saved {date}.json in {secs}s missing={missing}")


if __name__ == '__main__':
    main()
