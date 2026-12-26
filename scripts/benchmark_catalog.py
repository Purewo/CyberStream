"""Run from an isolated project root with PYTHONPATH=. and no production config."""
import gzip, hashlib, json, statistics, time
from datetime import datetime, timedelta
from sqlalchemy import event
from backend.app import create_app
from backend.app.extensions import db
from backend.app.models import Movie, MediaResource, Library, LibrarySource, StorageSource

app = create_app(dict(TESTING=True, SQLALCHEMY_DATABASE_URI='sqlite:///:memory:',
                      USER_MANAGEMENT_ENABLED=False, AUTH_ENABLED=False, API_TOKEN='', BOOTSTRAP_ADMIN_USERNAME=''))
queries = []
with app.app_context():
    db.session.add_all([Library(id=1, name='Demo', slug='demo'),
                        StorageSource(id=1, type='local', name='disk', config={'root_path':'/nonexistent-fixture'})])
    db.session.flush()
    db.session.add(LibrarySource(library_id=1,source_id=1,root_path='fixture',scan_order=0))
    for i in range(64):
        mid = f'00000000-0000-4000-8000-{i:012}'
        movie = Movie(id=mid, title=f'Demo {i}', tmdb_id=f'tv/{i}', category=[['科幻','动作','剧情','动画'][i % 4]],
                      cover='https://img.example/poster.jpg', scraper_source='TMDB', year=2025,
                      updated_at=datetime(2025,1,1)+timedelta(days=i), added_at=datetime(2025,1,1)+timedelta(days=i))
        db.session.add(movie)
        for j in range(60 if i==63 else 4):
            db.session.add(MediaResource(id=f'10000000-0000-4000-{i:04}-{j:012}',movie_id=mid,
                            source_id=1, path=f'fixture/{i}/{j}.mp4', season=j//30+1, episode=j%30+1, tech_specs={'resolution':'1080p'}))
    db.session.commit()
    event.listen(db.engine,'before_cursor_execute',lambda conn,cur,sql,*args:queries.append(sql.split()[0]))
client=app.test_client()
for path in ['homepage','libraries/1/movies?page_size=30','movies?page_size=30','movies?keyword=Demo&page_size=50',f'movies/{mid}',f'movies/{mid}/resources?season=1',f'movies/{mid}/resources']:
    times=[]
    for _ in range(6):
        queries.clear()
        start=time.perf_counter()
        r=client.get('/api/v1/'+path,headers={'Accept-Encoding':'gzip'})
        data=r.data
        times.append((time.perf_counter()-start)*1000)
        assert r.status_code==200,(path,r.status_code)
    raw=gzip.decompress(data) if r.headers.get('Content-Encoding')=='gzip' else data
    payload=json.loads(raw)['data']
    print(path,len(payload.get('items',[])) if 'sections' not in payload else sum(len(s['items']) for s in payload['sections']),len(data),len(raw),round(statistics.median(times[1:]),2),len(queries),flush=True)
    plain=client.get('/api/v1/'+path,headers={'Accept-Encoding':'gzip;q=0'})
    assert not plain.headers.get('Content-Encoding') and plain.json['data']==payload
    import re
    canonical=re.sub(rb'20\d\d-\d\d-\d\dT[0-9:.]+',b'TIME',json.dumps(payload,sort_keys=True).encode())
    print(hashlib.sha256(canonical).hexdigest())
