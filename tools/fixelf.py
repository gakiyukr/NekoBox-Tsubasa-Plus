import struct,sys
path=sys.argv[1]
data=bytearray(open(path,'rb').read())
e_shoff=struct.unpack_from('<Q',data,0x28)[0]
shentsize,shnum,shstrndx=struct.unpack_from('<HHH',data,58)
secs=[]
for i in range(shnum):
    name,typ,flags,addr,offset,size,link,info,align,entsize=struct.unpack_from('<IIQQQQIIQQ',data,e_shoff+i*shentsize)
    secs.append(dict(name=name,type=typ,offset=offset,size=size,link=link,info=info,entsize=entsize))
strsec=secs[shstrndx]
def sname(n):
    end=data.index(0,strsec['offset']+n); return bytes(data[strsec['offset']+n:end]).decode()
for s in secs: s['sname']=sname(s['name'])
dynsym=[s for s in secs if s['sname']=='.dynsym'][0]
dynstr=secs[dynsym['link']]
count=dynsym['size']//dynsym['entsize']
entries=[];names=[]
for i in range(count):
    off=dynsym['offset']+i*dynsym['entsize']
    entries.append(bytes(data[off:off+dynsym['entsize']]))
    st=struct.unpack_from('<I',data,off)[0]
    names.append(bytes(data[dynstr['offset']+st:data.index(0,dynstr['offset']+st)]).decode() if st else '')
gh=[s for s in secs if s['sname']=='.gnu.hash'][0]
nbuckets,symoffset,bloom_size,bloom_shift=struct.unpack_from('<IIII',data,gh['offset'])
def gnu(name):
    h=5381
    for c in name.encode(): h=(h*33+c)&0xffffffff
    return h
order=list(range(symoffset))+sorted(range(symoffset,count),key=lambda i: gnu(names[i])%nbuckets)
# new index for old i
newidx={old:new for new,old in enumerate(order)}
for new,old in enumerate(order):
    off=dynsym['offset']+new*dynsym['entsize']
    data[off:off+dynsym['entsize']]=entries[old]
newnames=[names[old] for old in order]
# versym
for s in secs:
    if s['sname']=='.gnu.version':
        vals=[struct.unpack_from('<H',data,s['offset']+2*i)[0] for i in range(count)]
        for new,old in enumerate(order): struct.pack_into('<H',data,s['offset']+2*new,vals[old])
        print('versym permuted')
# relocations
for s in secs:
    if s['type']==4:  # SHT_RELA
        n=s['size']//s['entsize']; changed=0
        for i in range(n):
            off=s['offset']+i*s['entsize']
            r_offset,r_info,r_addend=struct.unpack_from('<QQq',data,off)
            sym=r_info>>32; typ=r_info&0xffffffff
            if sym in newidx and newidx[sym]!=sym:
                struct.pack_into('<Q',data,off+8,(newidx[sym]<<32)|typ); changed+=1
        print(s['sname'],'rela updated',changed)
# rebuild .hash
def sysv(name):
    h=0
    for c in name.encode():
        h=(h<<4)+c; g=h&0xf0000000
        if g: h^=g>>24
        h&=~g
    return h&0xffffffff
for s in secs:
    if s['sname']=='.hash':
        nbucket,nchain=struct.unpack_from('<II',data,s['offset'])
        buckets=[0]*nbucket; chains=[0]*nchain
        for i,name in enumerate(newnames):
            if not name: continue
            b=sysv(name)%nbucket; chains[i]=buckets[b]; buckets[b]=i
        struct.pack_into(f'<{nbucket}I',data,s['offset']+8,*buckets)
        struct.pack_into(f'<{nchain}I',data,s['offset']+8+4*nbucket,*chains)
        print('.hash rebuilt')
    if s['sname']=='.gnu.hash':
        bloom_off=s['offset']+16; buckets_off=bloom_off+8*bloom_size; chain_off=buckets_off+4*nbuckets
        bloom=[0]*bloom_size; buckets=[0]*nbuckets; hashes={}
        for i in range(symoffset,count):
            if not newnames[i]: continue
            h=gnu(newnames[i]); hashes[i]=h
            bloom[(h//64)%bloom_size]|=(1<<(h%64))|(1<<((h>>bloom_shift)%64))
            b=h%nbuckets
            if buckets[b]==0: buckets[b]=i
        for j,v in enumerate(bloom): struct.pack_into('<Q',data,bloom_off+8*j,v)
        for j,v in enumerate(buckets): struct.pack_into('<I',data,buckets_off+4*j,v)
        for i in range(symoffset,count):
            h=hashes.get(i,0)
            stop=1 if i+1>=count or not newnames[i+1] or gnu(newnames[i+1])%nbuckets!=h%nbuckets else 0
            struct.pack_into('<I',data,chain_off+4*(i-symoffset),(h&~1)|stop)
        print('.gnu.hash rebuilt')
open(path,'wb').write(data)
print('done',path)
