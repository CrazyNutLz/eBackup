from scale_run import *
import importlib.util,zipfile,statistics,math
spec=importlib.util.spec_from_file_location('rb',lab.RESTORE)
rb=importlib.util.module_from_spec(spec);spec.loader.exec_module(rb)
rb.SERVER=base/'server'
rb.BACKUPS=rb.SERVER/'plugins/eBackup/backups'
rb.STATE=base/'offline'
rb.TEMPLATE=base/'notused'
def metrics():
 rows=[tuple(map(int,r.split(','))) for r in (base/'ticks.csv').read_text().splitlines() if r.count(',')==4]
 for mode,points in json.loads((base/'times.json').read_text()).items():
  for i in [0,1]:
   (a,w),(b,v)=points[i:i+2]
   batch=[r for r in rows if a<=r[0]<b]
   spans=[(y[1]-x[1])/1e6 for x,y in zip(batch,batch[1:])]
   work=[r[2]/1e6 for r in batch]
   print(mode,['control','backup'][i],len(batch),'seconds',round((b-a)/1000,3),'writes',v-w,'saves',batch[-1][3]-batch[0][3],'edits',batch[-1][4]-batch[0][4], 'TPS',round(1000/statistics.mean(spans),3))
   for name,l in [('tick work',work),('tick gap',spans)]:
    print(name,'avg, p50, p95, p99, max, >100ms',*[round(x,3) for x in [statistics.mean(l),*[sorted(l)[math.ceil(q*len(l))-1] for q in [.5,.95,.99,1]]]],sum(x>100 for x in l))
def verify(archive):
 start=time.monotonic()
 with zipfile.ZipFile(archive) as z:
  assert len(z.namelist())==len(set(z.namelist()))
  for dim in range(1100,1227):
   items,_=rb.entries(z,dim)
   assert z.read(items['uid.dat'])==rb.identity(rb.SERVER/'World'/rb.folder(dim),dim)
  total=regions=changed=0
  for name in z.namelist():
   data=z.read(name)
   if not name.endswith('.mca'):continue
   m=re.fullmatch(r'World/PERSONAL_DIM_(\d+)/region/r\.(-?\d+)\.(-?\d+)\.mca',name)
   assert m,name
   dim,x,zr=map(int,m.groups())
   regions+=1
   for slot,ent in enumerate(struct.unpack_from('>1024I',data)):
    if not ent:continue
    off=(ent>>8)*4096
    n,kind=struct.unpack_from('>IB',data,off)
    d=zlib.decompressobj({1:31,2:15}[kind])
    raw=d.decompress(data[off+5:off+4+n])
    assert d.eof and not d.unused_data and raw[0]==10 and raw.endswith(b'\0\0')
    for axis,value in [(b'x',x*32+slot%32),(b'z',zr*32+slot//32)]:
     assert b'\x03\0\x04'+axis+b'Pos'+struct.pack('>i',value) in raw,(name,slot)
    total+=1
   if x==2 and zr==0 and data[4096:4100]!=bytes(4):changed+=1
  print(archive.name,archive.stat().st_size,regions,total,'changed regions',changed,'validation seconds',round(time.monotonic()-start,2),flush=True)
  assert regions==4037 and total==922705 and changed==127
def restore(archive):
 # Build a separate boot directory. No original backup directory is copied.
 src=rb.SERVER
 dest=base/'restore'
 assert (base/'erase').exists() and 'ERASED AIR' in (base/'server.log').read_text('utf8',errors='replace')
 def ignore(path,names):
  if Path(path)==src:return ['plugins','logs','crash-reports']
  if Path(path)==src/'World':return [n for n in names if n.startswith('PERSONAL_DIM_')]
  return []
 shutil.copytree(src,dest,ignore=ignore)
 for file in ('bStats/config.yml','PluginMetrics/config.yml'):
  p=dest/'plugins'/file;p.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(src/'plugins'/file,p)
 world=dest/'World'/rb.folder(1100)
 world.mkdir()
 live=src/'World'/rb.folder(1100)
 rb.extract(archive,1100,world,live)
 assert rb.identity(world,1100)==rb.identity(live,1100)
 def center(path):
  data=(path/'region/r.0.0.mca').read_bytes()
  off=(int.from_bytes(data[:4],'big')>>8)*4096
  length=int.from_bytes(data[off:off+4],'big')
  return zlib.decompress(data[off+5:off+4+length])
 chest=b'\x08\0\x02id\0\x05Chest'
 assert chest not in center(live)
 assert chest in center(world) and b'\x02\0\x02id\x01\x08\x01\0\x05Count%' in center(world)
 print('Disk comparison PASS: chest absent after removal, diamond stack present in extracted region',flush=True)
 assert not (base/'restore.log').exists()
 launch('restore')
 try:
  wait('RESTORED diamonds=37 furnaces=.*')
  time.sleep(3)
 finally:stop()
if __name__=='__main__':
 metrics()
 archives=sorted(rb.BACKUPS.glob('*.zip'))
 if '--verify' in sys.argv:
  for a in archives:verify(a)
 if '--restore' in sys.argv:restore(archives[-1])
