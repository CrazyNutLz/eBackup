from pathlib import Path
import os,sys,shutil,struct,random,uuid,zlib,gzip,tempfile,concurrent.futures as cf
ROOT=Path(__file__).resolve().parents[1]
if 'EBACKUP_CORE' not in os.environ:
 os.environ['EBACKUP_CORE']=str(next((ROOT.parent/'Crucible/build/distributions').glob('*d88cd04-server.jar')))
os.environ.setdefault('EBACKUP_SERVER',str(ROOT/'target/lab-bae2a6iw/server'))
os.environ.setdefault('EBACKUP_HODGE',os.environ['EBACKUP_SERVER']+'/mods/hodgepodge-2.7.221.jar')
sys.argv.append('--hodge')
import lab
def template():
 data=(lab.SEED/'World/PERSONAL_DIM_1100/region/r.0.0.mca').read_bytes()
 p=(struct.unpack_from('>I',data,4)[0]>>8)*4096
 raw=zlib.decompress(data[p+5:p+4+struct.unpack_from('>I',data,p)[0]])
 assert raw.endswith(b'\0\0')
 return bytearray(raw[:-2]+b'\x07\0\x07LabData')
def generate(job):
 dest,i=job
 src=dest/'PERSONAL_DIM_1100'
 d=dest/f'PERSONAL_DIM_{1100+i}'
 if i>=16:
  shutil.copytree(src,d,ignore=shutil.ignore_patterns('r.[1-9]*.mca'))
  (d/'uid.dat').write_bytes(uuid.uuid4().bytes)
  f=d/'personalspace_metadata.cfg'
  f.write_text(f.read_text().replace('dimId=1100',f'dimId={1100+i}'))
  for name in ['level.dat','level.dat_old']:
   f=d/name
   f.write_bytes(gzip.compress(gzip.decompress(f.read_bytes()).replace(b'PERSONAL_DIM_1100',d.name.encode())))
 t=template()
 xx=t.index(b'\x03\0\x04xPos')+7
 zz=t.index(b'\x03\0\x04zPos')+7
 rng=random.Random(i)
 for j in range(28 if i<100 else 27):
  k=i*28+j if i<100 else 2800+(i-100)*27+j
  n,r=divmod(922705-127*625,3529)
  buf=bytearray(8192)
  for s in range(n+(k<r)):
   struct.pack_into('>i',t,xx,(j+2)*32+s%32)
   struct.pack_into('>i',t,zz,s//32)
   m=10000 if s%31==1 else 1100
   data=zlib.compress(t+struct.pack('>I',m)+rng.randbytes(m)+b'\0\0',1)
   span=(len(data)+5)//4096+1
   struct.pack_into('>I',buf,s*4,(len(buf)//4096)*256+span)
   buf.extend((struct.pack('>IB',len(data)+1,2)+data).ljust(span*4096,b'\0'))
  (d/f'region/r.{j+2}.0.mca').write_bytes(buf)
 return i
if __name__=='__main__':
 base=Path(tempfile.mkdtemp(prefix='scale-',dir=ROOT/'target'))
 print(base,flush=True)
 server=lab.setup(base)
 import subprocess
 subprocess.run(['javac','-proc:none','--release','8','-cp',str(server/'*'),'-d',str(base/'probe'),str(ROOT/'tests/ScaleTick.java')],check=True)
 subprocess.run(['jar','cf',str(server/'mods/ScaleTick.jar'),'-C',str(base/'probe'),'.'],check=True)
 shutil.copyfile(lab.BUILT,server/'plugins/eBackup.jar')
 with cf.ProcessPoolExecutor(3) as pool:
  for i in pool.map(generate,[(server/'World',i) for i in range(127)]):
   if i%10==0:print(i,flush=True)
 files=list((server/'World').glob('PERSONAL_DIM_*/region/*.mca'))
 print(len(files),sum(f.stat().st_size for f in files),flush=True)
 assert len(files)==4037
 (base/'ready').touch()
