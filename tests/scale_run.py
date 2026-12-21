from scale_seed import *
import subprocess,threading,time,json,re
base=ROOT/'target'/sys.argv[1]
assert base.resolve().parent==ROOT/'target' and base.name.startswith('scale-') and (base/'ready').is_file()
def launch(folder):
 global proc,log
 server=base/folder
 log=base/(folder+'.log')
 cfg=(server/'server.properties').read_text()
 assert all(s in cfg.splitlines() for s in ('server-ip=127.0.0.1','server-port=35973','enable-rcon=false','white-list=true'))
 with log.open('wb') as stream:
  proc=subprocess.Popen(['java','-XX:ActiveProcessorCount=4','-Xms1G','-Xmx5G','-Dcrucible.skipLibraryVerification=true','-Duser.language=en','@crucible-java9args.txt','-jar',next(server.glob('Crucible-*-server.jar')).name,'nogui'],cwd=server,stdin=subprocess.PIPE,stdout=stream,stderr=subprocess.STDOUT,creationflags=subprocess.CREATE_NO_WINDOW)
def command(text):
 proc.stdin.write((text+'\n').encode());proc.stdin.flush()
def wait(pattern,timeout=140,offset=0):
 end=time.time()+timeout
 while time.time()<end:
  match=re.search(pattern,log.read_text('utf8',errors='replace')[offset:])
  if match:
   print(match[0],flush=True);return match[0]
  if proc.poll()!=None:break
  time.sleep(.1)
 raise RuntimeError(pattern)
def stop():
 if proc.poll()==None:
  command('stop')
  proc.wait(100)
 assert proc.returncode==0
def writer(shard):
 # Only change the first slot of distant synthetic regions. Never target active Minecraft chunks.
 t=template()
 xx=t.index(b'\x03\0\x04xPos')+7
 zz=t.index(b'\x03\0\x04zPos')+7
 struct.pack_into('>i',t,xx,64)
 struct.pack_into('>i',t,zz,0)
 files=[base/f'server/World/PERSONAL_DIM_{1100+i}/region/r.2.0.mca' for i in range(shard,127,4)]
 rng=random.Random(44+shard)
 while not done.is_set():
  index=counter[shard]%len(files)
  data=zlib.compress(t+struct.pack('>I',1100)+rng.randbytes(1100)+b'\0\0',1)
  record=struct.pack('>IB',len(data)+1,2)+data
  assert len(record)<4096
  with files[index].open('r+b',buffering=0) as f:
   assert f.read(4)==b'\0\0\2\1'
   f.seek(8192);f.write(record[:640]);time.sleep(.001);f.write(record[640:])
   f.seek(4096);f.write(struct.pack('>I',int(time.time())))
  counter[shard]+=1
  time.sleep(.002)
def now():return [time.time_ns()//1000000,sum(counter)]
def run():
 assert not (base/'server.log').exists()
 launch('server')
 try:
  wait('LOAD_READY worlds=127')
  threads=[threading.Thread(target=writer,args=(i,),daemon=True) for i in range(4)]
  for th in threads:th.start()
  times={}
  for mode in ('normal','slow'):
   if mode=='slow': (base/'slow').touch()
   time.sleep(8)
   times[mode]=[now()]
   print(mode,'control',flush=True)
   time.sleep(35)
   offset=len(log.read_text('utf8',errors='replace'))
   times[mode].append(now())
   command('ebackup backuplocal')
   result=wait('Local backup complete!.*|Backup failed.*',480,offset)
   times[mode].append(now())
   (base/'times.json').write_text(json.dumps(times))
   assert all(th.is_alive() for th in threads) and 'complete!' in result
   time.sleep(4)
  done.set()
  for th in threads:th.join()
  (base/'erase').touch()
  wait('ERASED AIR',15)
  time.sleep(3)
 finally:
  done.set();stop()
if __name__=='__main__':
 done=threading.Event();counter=[0]*4
 run()
