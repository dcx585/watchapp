#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""add_note.py — 向当日/指定日期记录追加笔记
用法: python3 add_note.py "笔记内容" [YYYY-MM-DD]
"""
import json, os, sys
from datetime import datetime, timezone, timedelta
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from fetch_common import DATA_DIR, TZ

RECS = os.path.join(DATA_DIR, 'records')

def main():
    text = sys.argv[1]
    date = sys.argv[2] if len(sys.argv) > 2 else datetime.now(TZ).strftime('%Y-%m-%d')
    p = os.path.join(RECS, date + '.json')
    if not os.path.exists(p):
        print(f'NO_RECORD {date}')
        return
    with open(p) as fh:
        rec = json.load(fh)
    rec.setdefault('notes', []).append(
        {'t': datetime.now(TZ).strftime('%m-%d %H:%M'), 'x': text})
    with open(p, 'w') as fh:
        json.dump(rec, fh, ensure_ascii=False, indent=1)
    # 同步索引
    idx_path = os.path.join(RECS, 'index.json')
    if os.path.exists(idx_path):
        with open(idx_path) as fh:
            idx = json.load(fh)
        for e in idx:
            if e['date'] == date:
                e['notes'] = len(rec['notes'])
        with open(idx_path, 'w') as fh:
            json.dump(idx, fh, ensure_ascii=False, indent=1)
    print(f'NOTE_SAVED {date}')

if __name__ == '__main__':
    main()
