# Extract selected members of a remote zip via HTTP range requests.
import urllib.request, struct, zlib, sys, os, re
URL=sys.argv[1]; OUT=sys.argv[2]; PAT=re.compile(sys.argv[3])
def rng(a,b):
    r=urllib.request.Request(URL,headers={'Range':'bytes=%d-%d'%(a,b)})
    return urllib.request.urlopen(r,timeout=100).read()
size=int(urllib.request.urlopen(urllib.request.Request(URL,method='HEAD')).headers['Content-Length'])
tail=rng(size-65536-22,size-1)
i=tail.rfind(b'PK\x05\x06'); eocd=tail[i:]
cd_size,cd_off=struct.unpack('<II',eocd[12:20])
if cd_off==0xffffffff or eocd[10:12]==b'\xff\xff':
    j=tail.rfind(b'PK\x06\x06'); z=tail[j:]
    cd_size,cd_off=struct.unpack('<QQ',z[40:56])
cd=rng(cd_off,cd_off+cd_size-1)
p=0; ents=[]
while p<len(cd) and cd[p:p+4]==b'PK\x01\x02':
    meth,=struct.unpack('<H',cd[p+10:p+12]); csz,usz=struct.unpack('<II',cd[p+20:p+28])
    nl,el,cl=struct.unpack('<HHH',cd[p+28:p+34]); off,=struct.unpack('<I',cd[p+42:p+46])
    ext_attr,=struct.unpack('<I',cd[p+38:p+42])
    name=cd[p+46:p+46+nl].decode(); extra=cd[p+46+nl:p+46+nl+el]
    q=0
    while q<len(extra):
        hid,hl=struct.unpack('<HH',extra[q:q+4])
        if hid==1:
            vals=extra[q+4:q+4+hl]; k=0
            if usz==0xffffffff: usz,=struct.unpack('<Q',vals[k:k+8]); k+=8
            if csz==0xffffffff: csz,=struct.unpack('<Q',vals[k:k+8]); k+=8
            if off==0xffffffff: off,=struct.unpack('<Q',vals[k:k+8]); k+=8
        q+=4+hl
    ents.append((name,meth,csz,usz,off,ext_attr>>16)); p+=46+nl+el+cl
sel=[e for e in ents if PAT.search(e[0]) and not e[0].endswith('/')]
print(len(ents),'entries',len(sel),'selected',sum(e[2] for e in sel)//1024,'KiB compressed')
# group contiguous reads
sel.sort(key=lambda e:e[4])
chunks=[];cur=None
for e in sel:
    end=e[4]+30+len(e[0])+e[2]+1024
    if cur and e[4]-cur[1]<200000 and end-cur[0]<32_000_000: cur[1]=end; cur[2].append(e)
    else:
        cur=[e[4],end,[e]]; chunks.append(cur)
for a,b,es in chunks:
    data=rng(a,min(b,size-1))
    for name,meth,csz,usz,off,mode in es:
        o=off-a; nl,el=struct.unpack('<HH',data[o+26:o+30]); s=o+30+nl+el
        raw=data[s:s+csz]
        buf=zlib.decompress(raw,-15) if meth==8 else raw
        path=os.path.join(OUT,name); os.makedirs(os.path.dirname(path),exist_ok=True)
        if (mode & 0o170000)==0o120000:
            if os.path.lexists(path): os.remove(path)
            os.symlink(buf.decode(),path)
        else:
            open(path,'wb').write(buf)
            if mode & 0o111: os.chmod(path,0o755)
print('done')
