"""Fetch pinned Java compile dependencies; existing verified JARs are reused."""
from pathlib import Path
import argparse,hashlib,json,urllib.request,zipfile,io
ROOT=Path(__file__).resolve().parents[1]
def digest(path):
 with open(path,'rb')as f:return hashlib.file_digest(f,'sha256').hexdigest()
def prepare(target):
 target=Path(target);target.mkdir(parents=True,exist_ok=True)
 manifest=json.loads((ROOT/'third_party/java-dependencies.json').read_text('utf8'));paths=[]
 for dep in manifest['dependencies']:
  dest=target/dep['destination'];paths.append(dest)
  if dest.is_file()and digest(dest)==dep['sha256']:continue
  request=urllib.request.Request(dep['url'],headers={'User-Agent':'JCam-source-builder'})
  with urllib.request.urlopen(request,timeout=60)as response:
   archive=response.read(32*1024*1024+1)
  if len(archive)>32*1024*1024:raise ValueError('Compile dependency exceeds expected size')
  if dep.get('archiveSha256')and hashlib.sha256(archive).hexdigest()!=dep['archiveSha256']:raise ValueError('Dependency archive checksum mismatch: '+dep['name'])
  with zipfile.ZipFile(io.BytesIO(archive))as z:data=z.read(dep['member'])
  if hashlib.sha256(data).hexdigest()!=dep['sha256']:raise ValueError('Dependency JAR checksum mismatch: '+dep['name'])
  partial=dest.with_suffix('.partial');partial.write_bytes(data);partial.replace(dest)
  print('Verified dependency',dep['name'],flush=True)
 return paths
if __name__=='__main__':
 p=argparse.ArgumentParser();p.add_argument('--out',type=Path,default=ROOT/'.cache/java');args=p.parse_args();prepare(args.out)
