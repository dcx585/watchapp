#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""watch_check.py — 盘中风险哨兵（10分钟一轮）

用法: python3 watch_check.py [--force]
--force: 跳过交易时段判断（测试用），通知照发
"""
import json, os, sys, time
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from fetch_common import (index_snapshot, futures_snapshot, load_watchlist,
                          load_state, save_state, in_trading_hours,
                          notify, now_bj, DATA_DIR)

DEDUP_SEC = 1800  # 30分钟去重


def save_live(payload):
    p = os.path.join(DATA_DIR, 'live.json')
    with open(p, 'w') as fh:
        json.dump(payload, fh, ensure_ascii=False, indent=1)


def main():
    force = '--force' in sys.argv
    if not force and not in_trading_hours():
        return
    ts = now_bj().strftime('%H:%M:%S')
    idx = index_snapshot()
    fut = futures_snapshot()
    alerts = []
    st = load_state()

    # ---- 规则1: 期指基差危机指纹 ----
    prev = st.get('prev_close_basis', {})  # {IF: basis_pct昨日收盘}
    for p in ('IM', 'IC'):
        r = fut.get(p, {})
        bp = r.get('basis_pct')
        if bp is None:
            continue
        if bp <= -3.0:
            alerts.append((f'{p}基差危机', f'{p}基差率{bp:.2f}%，贴水深度越过-3%警戒线'))
        pp = prev.get(p)
        if pp is not None:
            jump = bp - pp  # 负值更大=扩张
            if jump <= -1.0:
                alerts.append((f'{p}贴水跳扩', f'{p}基差{bp:.2f}%较昨收{pp:.2f}%扩张{abs(jump):.2f}pp'))
            widen = pp - bp
            if 0.30 <= widen < 1.0 and bp <= -2.5:
                alerts.append((f'{p}贴水加速', f'{p}基差{bp:.2f}%较昨收{pp:.2f}%扩张{widen:.2f}pp，贴水加深中'))

    # ---- 规则3: 急跌 ----
    for c in ('sh000688', 'sz399006'):
        r = idx.get(c, {})
        if r.get('pct') is not None and r['pct'] <= -2.5:
            alerts.append(('急跌', f"{r['name']} {r['pct']:.2f}%，现价{r['price']}"))

    # ---- 规则2/FR-007: 自选价位触及（双向） ----
    wl = load_watchlist()
    for item in wl.get('items', []):
        code = item['code']
        r = idx.get(code)
        if not r or r.get('status') != 'ok':
            continue
        cur = r['price']
        for lv in item.get('levels', []):
            if not lv.get('price'):
                continue
            lp, side, label = lv['price'], lv.get('side'), lv['label']
            hit = None
            if side in ('down', 'both') and cur <= lp:
                hit = f"跌破{label} {lp}"
            elif side in ('up', 'both') and cur >= lp:
                hit = f"触及{label} {lp}"
            # 触及=当日曾进入阈值区间即报（盘中最低价穿越法更稳）
            if not hit and side == 'down' and r.get('low') and r['low'] <= lp and cur > lp:
                hit = f"盘中下探{label} {lp}后回稳"
            if not hit and side == 'up' and r.get('high') and r['high'] >= lp and cur < lp:
                hit = f"盘中触及{label} {lp}后回落"
            if hit:
                alerts.append((f"{item['name']}", hit + f"，现价{cur}（{r['pct']:+.2f}%）"))

    # ---- 去重 & 通知 ----
    fired = st.get('fired', {})
    tn = time.time()
    new_fired = {k: v for k, v in fired.items() if tn - v < DEDUP_SEC}
    sent = 0
    for kind, body in alerts:
        key = kind + '|' + body.split('，')[0]
        if tn - new_fired.get(key, 0) < DEDUP_SEC:
            continue
        notify('⚠️ ' + kind, body)
        new_fired[key] = tn
        sent += 1

    # ---- 状态更新（收盘后存基差基线） ----
    if now_bj().hour >= 15 and now_bj().hour < 16:
        base = {}
        for p, r in fut.items():
            if r.get('basis_pct') is not None:
                base[p] = r['basis_pct']
        if base:
            st['prev_close_basis'] = base
    st['fired'] = new_fired
    save_state(st)

    save_live({'time': ts, 'date': now_bj().strftime('%Y-%m-%d'),
               'indices': idx, 'futures': fut, 'alerts': alerts})
    # 数据落盘后立即重嵌入仪表盘（下次打开即为新数据）
    try:
        import subprocess
        subprocess.run(['python3', os.path.join(os.path.dirname(os.path.abspath(__file__)), 'export_html.py')],
                       capture_output=True, text=True, timeout=60)
    except Exception:
        pass
    if sent or force:
        print(f"{ts} sent={sent} alerts={len(alerts)}")


if __name__ == '__main__':
    main()
