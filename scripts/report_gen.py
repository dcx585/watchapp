#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""report_gen.py — 周/月/季报生成器

用法:
  python3 report_gen.py auto [YYYY-MM-DD]   # 08:30 定时调用: 周一→周报, 每月1日→月报, 季首月1日→季报
  python3 report_gen.py weekly|monthly|quarterly [YYYY-MM-DD]

数据来源: data/records/*.json（盘后 daily_close.py 累积）。
记录覆盖不足时如实标注，绝不编数。
"""
import glob, json, os, re, sys
from datetime import datetime, date, timedelta

BASE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RECS = os.path.join(BASE, 'data', 'records')
RPT = os.path.join(BASE, 'data', 'reports')
TZ = timedelta(hours=8)

IDX = [('上证', 'sh000001'), ('深成', 'sz399001'), ('创业板', 'sz399006'),
       ('科创50', 'sh000688'), ('上证50', 'sh000016'), ('沪深300', 'sh000300'),
       ('中证500', 'sh000905'), ('中证1000', 'sh000852')]


def period_safe(kind, d):
    """更直白的区间计算"""
    if kind == 'weekly':
        this_mon = d - timedelta(days=d.weekday())
        start, end = this_mon - timedelta(days=7), this_mon - timedelta(days=1)
    elif kind == 'monthly':
        first = d.replace(day=1)
        end = first - timedelta(days=1)
        start = end.replace(day=1)
    else:
        qm = ((d.month - 1) // 3) * 3 + 1          # 本季度首月 (1/4/7/10)
        prev_q_mid = qm - 1 or 12                   # 上一季度中间月: 12/2/... 直接取上季末月
        prev_q_last = qm - 1                        # 上季度末月份数 (0→12)
        if prev_q_last == 0:
            end = date(d.year - 1, 12, 31)
            start = date(d.year - 1, 10, 1)
        else:
            end = date(d.year, prev_q_last, 1)
            end = date(d.year, prev_q_last, 28) + timedelta(days=4)
            end = end.replace(day=1) - timedelta(days=1)
            start = end.replace(day=1)
    return start, end


def load_records(start, end):
    out = []
    for f in sorted(glob.glob(os.path.join(RECS, '????-??-??.json'))):
        ds = os.path.basename(f)[:10]
        try:
            dd = datetime.strptime(ds, '%Y-%m-%d').date()
        except ValueError:
            continue
        if start <= dd <= end:
            with open(f, encoding='utf-8') as fh:
                out.append((ds, json.load(fh)))
    return out


def margin_delta(txt):
    """从两融电报提取当日变动(亿, 带符号)，拿不到返回 None"""
    if not txt:
        return None
    m = re.search(r'(减少|增加)([\d.]+)亿', txt)
    if not m:
        return None
    v = float(m.group(2))
    return -v if m.group(1) == '减少' else v


def liantai(txt):
    if not txt:
        return (None, None)
    m1 = re.search(r'共(\d+)股涨停', txt or '')
    m2 = re.search(r'晋级率(\d+)%', txt or '')
    return (int(m1.group(1)) if m1 else None, int(m2.group(2) if m2.lastindex == 2 else m2.group(1)) if m2 else None)


def build(kind, recs, start, end):
    L = []
    cn = {'weekly': '周报', 'monthly': '月报', 'quarterly': '季报'}
    L.append(f'## {cn[kind]} {start} ~ {end}（数据覆盖 {len(recs)} 个交易日）')
    L.append('')
    if not recs:
        L.append('全期无盘后记录，无法出报。')
        return '\n'.join(L)
    L.append(f'⚠️ 记录自 {recs[0][0]} 起，{cn[kind]}区间更早部分无数据，以下统计仅覆盖已有区间。'
             if len(recs) < 5 and kind != 'weekly' else '')
    # 1. 指数区间涨跌
    L.append('### 区间涨跌')
    first, last = recs[0][1], recs[-1][1]
    for nm, code in IDX:
        a, b = first['indices'].get(code, {}), last['indices'].get(code, {})
        if a.get('price') and b.get('price') and a.get('prev'):
            cum = (last['indices'][code]['price'] / first['indices'][code]['prev'] - 1) * 100
            L.append(f'- {nm}: {cum:+.2f}%（{first["indices"][code]["prev"]} → {last["indices"][code]["price"]}）')
    # 2. 科创50 逐日
    L.append('')
    L.append('### 科创50 逐日 / 期指')
    kc = [(ds, r['indices'].get('sh000688', {}).get('pct'),
           r['futures'].get('IM', {}).get('basis_pct'),
           r['futures'].get('IM', {}).get('d_oi')) for ds, r in recs]
    ups = sum(1 for x in kc if x[1] is not None and x[1] > 0)
    L.append(f'- 上涨 {ups} 天 / 下跌 {len(kc)-ups} 天')
    bases = [x[2] for x in kc if x[2] is not None]
    dois = [x[3] for x in kc if x[3] is not None]
    if bases:
        L.append(f'- IM基差区间: 最深 {min(bases):.2f}% ~ 最浅 {max(bases):.2f}%')
    if dois:
        L.append(f'- IM持仓日增合计: {sum(dois):+.0f} 手（负=整体减仓/空头回补）')
    for ds, p, b, doi in kc:
        L.append(f'  - {ds}: 科创50 {p:+.2f}% | IM {b:+.2f}% ΔOI {doi:+.0f}')
    # 3. 两融
    L.append('')
    L.append('### 两融（当日变动，亿）')
    md = [(ds, margin_delta(r.get('margin_telegram'))) for ds, r in recs]
    mdv = [v for _, v in md if v is not None]
    if mdv:
        L.append(f'- 区间合计 {sum(mdv):+.1f} 亿（{len(mdv)}天有数）')
        for ds, v in md:
            if v is not None:
                L.append(f'  - {ds}: {v:+.1f}')
    else:
        L.append('- 该区间两融电报缺失')
    # 4. 宽度
    L.append('')
    L.append('### 涨停/晋级率')
    for ds, r in recs:
        zt, jj = liantai(r.get('lianban_telegram'))
        L.append(f'  - {ds}: 涨停{zt or "?"} 晋级率{jj if jj is not None else "?"}%')
    # 5. ETF 份额逐日变动
    L.append('')
    L.append('### ETF 份额变动（万份）')
    prev_vol = {}
    for ds, r in recs:
        es = r.get('etf_shares', {})
        vol = es.get('vol_wan', {})
        for k, v in vol.items():
            if k in prev_vol and prev_vol[k] and abs(v - prev_vol[k]) > 1:
                L.append(f'  - {ds} {k}: {v - prev_vol[k]:+.0f}')
            prev_vol[k] = v
    txt = '\n'.join(x for x in L if x != '')
    return txt


def main():
    kind = sys.argv[1] if len(sys.argv) > 1 else 'auto'
    today = date.today()
    if len(sys.argv) > 2:
        today = datetime.strptime(sys.argv[2], '%Y-%m-%d').date()
    if kind == 'auto':
        if today.weekday() == 0:
            kind = 'weekly'
        elif today.day == 1:
            kind = 'quarterly' if today.month in (1, 4, 7, 10) else 'monthly'
        else:
            return  # 今日无报告任务，静默退出
    start, end = period_safe(kind, today)
    recs = load_records(start, end)
    txt = build(kind, recs, start, end)
    os.makedirs(RPT, exist_ok=True)
    path = os.path.join(RPT, f'{kind}_{end.isoformat()}.md')
    with open(path, 'w', encoding='utf-8') as fh:
        fh.write(txt)
    print(txt)
    print(f'\n[saved: {path}]')


if __name__ == '__main__':
    main()
