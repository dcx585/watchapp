import hashlib, json, subprocess, sys, urllib.parse, datetime

UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36'

def sign(p):
    q = '&'.join('%s=%s' % (k, v) for k, v in sorted(p.items()))
    return hashlib.md5(hashlib.sha1(q.encode()).hexdigest().encode()).hexdigest()

def fetch(last_time='', rn=30):
    p = {'app': 'CailianpressWeb', 'os': 'web', 'sv': '8.4.6', 'rn': str(rn),
         'refresh_type': '1', 'category': '', 'last_time': str(last_time)}
    p['sign'] = sign(p)
    url = 'https://www.cls.cn/v1/roll/get_roll_list?' + urllib.parse.urlencode(p)
    r = subprocess.run(['curl', '-sS', '--max-time', '25', '-A', UA,
                        '-H', 'Referer: https://www.cls.cn/telegraph', url],
                       capture_output=True, text=True)
    return json.loads(r.stdout)

def items(last_time='', rn=30):
    d = fetch(last_time, rn)
    return d.get('data', {}).get('roll_data', [])

if __name__ == '__main__':
    pages = int(sys.argv[1]) if len(sys.argv) > 1 else 3
    lt = ''
    for _ in range(pages):
        arr = items(lt)
        if not arr:
            break
        for it in arr:
            t = datetime.datetime.fromtimestamp(it.get('ctime'))
            txt = (it.get('content') or '').replace('\n', ' ')
            print('[%s] %s' % (t.strftime('%m-%d %H:%M'), txt))
        lt = arr[-1].get('ctime')
