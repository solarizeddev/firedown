# field-coded ES -> TS with one PES per FRAME (both fields, AUD before each), as broadcast encoders send it, or per FIELD
import re,sys,struct
es=open('paff.264','rb').read()
mode=sys.argv[1]; out=sys.argv[2]
idx=[m.start() for m in re.finditer(b'\x00\x00\x01',es)]
nals=[]
for k,i in enumerate(idx):
    s=i+3; e=idx[k+1] if k+1<len(idx) else len(es)
    while e>s and es[e-1]==0: e-=1
    nals.append(es[s:e])
# one slice per field in this stream
fields=[];pre=b''
ps=[n for n in nals if (n[0]&31) in (7,8)]
for n in nals:
    t=n[0]&31
    if t in (7,8): continue
    fields.append(n)
assert len(fields)==100,len(fields)
SC=b'\x00\x00\x00\x01'
# exp golomb
class R:
    def __init__(s,b): s.b=b;s.p=0
    def u(s,n):
        v=0
        for _ in range(n): v=v<<1|(s.b[s.p>>3]>>(7-(s.p&7))&1); s.p+=1
        return v
    def ue(s):
        z=0
        while s.u(1)==0: z+=1
        return (1<<z)-1+(s.u(z) if z else 0)
sps=[n for n in ps if n[0]&31==7][0]
r=R(sps[1:].replace(b'\x00\x00\x03',b'\x00\x00')); r.u(24); r.ue(); l2fn=r.ue()+4; pt=r.ue(); assert pt==0,pt; l2poc=r.ue()+4; r.ue(); r.u(1); r.ue(); r.ue(); mbs=r.u(1); print('frame_mbs_only',mbs,'poclen',l2poc)
def hdr(n):
    r=R(n[1:40].replace(b'\x00\x00\x03',b'\x00\x00')); r.ue(); st=r.ue()%5; r.ue(); r.u(l2fn); f=r.u(1); bot=r.u(1) if f else 0
    if n[0]&31==5: r.ue()
    return st,f,bot,r.u(l2poc)
H=[hdr(n) for n in fields]
frames=[(H[i],fields[i],H[i+1],fields[i+1]) for i in range(0,100,2)]
assert all(a[1]==1 and a[2]==0 and b[2]==1 for a,_,b,_ in frames)
# pts from POC within each IDR period
pts=[];base=0;cur=[]
def flush():
    global cur,base
    order=sorted(range(len(cur)),key=lambda k:cur[k])
    res=[0]*len(cur)
    for rank,k in enumerate(order): res[k]=base+rank
    pts.extend(res); base+=len(cur); cur=[]
for a,fa,b,fb in frames:
    if fa[0]&31==5: flush()
    cur.append(a[3])
flush()
def crc(d):
    c=0xffffffff
    for x in d:
        c^=x<<24
        for _ in range(8): c=((c<<1)^0x04c11db7)&0xffffffff if c&0x80000000 else (c<<1)&0xffffffff
    return struct.pack('>I',c)
cc={}
def pkt(pid,payload,start,pcr=None):
    o=b''
    while payload or start:
        c=cc.get(pid,0); cc[pid]=(c+1)&15
        af=b''
        if start and pcr is not None:
            p=pcr; af=bytes([0x50])+struct.pack('>IH',p>>1,((p&1)<<15)|0x7e00)
        room=184-(len(af)+1 if af else 0)
        d=payload[:room]; payload=payload[room:]
        if len(d)<room:
            fill=room-len(d)
            if af: af+=b'\xff'*fill
            elif fill==1: af=None
            else: af=b'\x00'+b'\xff'*(fill-2)
        if af is None: body=b'\x00'+d; ctl=0x30
        elif af: body=bytes([len(af)])+af+d; ctl=0x30
        else: body=d; ctl=0x10
        q=bytes([0x47,(0x40 if start else 0)|pid>>8,pid&255,ctl|c])+body
        assert len(q)==188,len(q); o+=q; start=False
    return o
def sec(pid,tid,body):
    s=bytes([tid])+struct.pack('>H',0xb000|len(body)+4)+body; s+=crc(s)
    return pkt(pid,b'\x00'+s+b'\xff'*(183-len(s)),True)
pat=lambda: sec(0,0,b'\x00\x01\xc1\x00\x00\x00\x01\xe1\x00')
pmt=lambda: sec(0x100,2,b'\x00\x01\xc1\x00\x00\xe1\x01\xf0\x00\x1b\xe1\x01\xf0\x00')
def ts5(f,t): return bytes([f<<4|(t>>30&7)<<1|1,t>>22&255,(t>>15&127)<<1|1,t>>7&255,(t&127)<<1|1])
def pes(d,p,dt,pcr):
    return pkt(0x101,b'\x00\x00\x01\xe0\x00\x00\x80\xc0\x0a'+ts5(3,p)+ts5(1,dt)+d,True,pcr)
o=b'';AUD=SC+b'\x09\xf0'
for k,(a,fa,b,fb) in enumerate(frames):
    dt=90000+k*3600; p=90000+(pts[k]+1)*3600
    if fa[0]&31==5: o+=pat()+pmt(); hd=b''.join(SC+n for n in ps)
    else: hd=b''
    if mode=='frame': o+=pes(AUD+hd+SC+fa+AUD+SC+fb,p,dt,dt-9000)
    elif mode=='frame1aud': o+=pes(AUD+hd+SC+fa+SC+fb,p,dt,dt-9000)
    else: o+=pes(AUD+hd+SC+fa,p,dt,dt-9000)+pes(AUD+SC+fb,p+1800,dt+1800,dt+1800-9000)
open(out,'wb').write(o)
