from PIL import Image,ImageDraw
import json,uuid,base64
from pathlib import Path
here=Path(__file__).resolve().parent
assets=here.parents[1]/'src/main/resources/assets/aeroportal'
def save(path,data):
    path.write_text(json.dumps(data,separators=(',',':'))+'\n')
def uid(name):
    return str(uuid.uuid5(uuid.NAMESPACE_URL,'aeroportal/frame/'+name))
atlas=Image.new('RGB',(128,128))
for m in range(16):
    im=Image.new('RGB',(32,32),'#323442')
    d=ImageDraw.Draw(im)
    def box(x,y,r,b,c):
        d.rectangle((x,y,r,b),'#'+c)
    def panel(x,y,r,b):
        box(x,y,r,b,'515569')
        box(x,y,r-1,b-1,'abb7ca')
        box(x,y,r-1,b-2,'d7cde8')
        box(x,y,r-1,y,'fff6ff')
        box(x,y,x,b-2,'edeff9')
    def pin(x,y):
        box(x-1,y-1,x+3,y+3,'151820')
        box(x,y,x+2,y+2,'624224')
        box(x,y,x+2,y+1,'d7a65e')
        box(x,y,x+1,y,'ffebad')
    box(0,0,31,31,'222533')
    box(1,1,30,30,'515569')
    box(1,2,30,29,'323442')
    if m in (1,2,4,5,8,10):
        v=m in (1,4,5)
        left=m&(4 if v else 8)
        right=m&(1 if v else 2)
        box(0,1,31,28,'424457')
        box(0,2,31,3,'515569')
        box(0,14,31,17,'151820')
        box(0,15,31,16,'49216c')
        box(0,15,31,15,'7641ba')
        box(0,0,31,1,'f0f2fc')
        box(0,2,31,2,'8490a2')
        box(0,11,31,12,'624224')
        box(0,11,31,11,'d7a65e')
        for x in range(32):
            t=max(0,min(4,x-10))
            y=7-t
            box(x,y,x,y+6,'818d9f')
            box(x,y,x,y+5,['d7cde8','ded4ef','d7cde8','dae0e8'][x//8])
            box(x,y,x,y,'fff6ff')
            if x<17:
                h=30-max(0,x-9)
                box(x,19,x,h,'8490a2')
                box(x,19,x,h-2,'d7dde5')
                box(x,19,x,19,'ffffff')
        for x in [19,23,27]:
            box(x,21,x+2,27,'818d9f')
            box(x,20,x+2,26,'232732')
            box(x,21,x+1,26,'0f121a')
        box(3,0,6,6,'624224')
        box(3,0,5,5,'d7a65e')
        box(3,0,5,0,'ffebad')
        box(0,24,2,31,'624224')
        box(0,24,1,30,'d7a65e')
        box(0,24,1,24,'ffebad')
        pin(6,24)
        for x,on in [(0,left),(30,right)]:
            if not on:
                box(x,2,x+1,30,'232732')
                box(x,13,x+1,18,'e3b36a')
        if v: im=im.transpose(Image.Transpose.ROTATE_90)
    else:
        for i in range(4):
            panel(0,0,8,3)
            panel(0,0,3,8)
            pin(4,4)
            if m&(1<<i):
                box(12,0,19,6,'151820')
                box(15,0,16,5,'7641ba')
                box(13,1,13,4,'d7a65e')
                box(18,1,18,4,'d7a65e')
            im=im.transpose(Image.Transpose.ROTATE_90)
            d=ImageDraw.Draw(im)
        for y in range(32):
            for x in range(32):
                a,b=abs(x-15.5),abs(y-15.5)
                r=max(a,b,(a+b)*.707)
                if r>12:continue
                c=['151820','624224','ffe5a1','d7a65e','a56a33','624224','151820','8852e4','352951'][min(8,int((12-r)*1.6))]
                if r<7:c='232034'
                if a+b<=8:c='101529'
                if a+b<=7:
                    c=(('c89bff' if a>b else '8852e4') if x<16 else ('8852e4' if a>b else '552ab7')) if y<16 else ('7641ba' if x<16 else '360b98')
                    if a+b<=3:c='f3e3ff' if x<16 else 'c89bff'
                    if x==15 and y<=15:c='ffffff'
                if 9<=r<=11:c=['ffe5a1','e3b36a','d7a65e','a56a33'][min(3,int((r-9)*2))]
                box(x,y,x,y,c)
    atlas.paste(im,(m%4*32,m//4*32))
# Spare swatch on rail tile 1 (use separate larger sheet instead of overwriting the rail).
sheet=Image.new('RGB',(256,256),'#323442')
sheet.paste(atlas)
atlas=sheet
for y in range(10):
    for x in range(10):
        c=('c89bff' if y<x else '8852e4') if x+y<9 else ('7641ba' if y<x else '552ab7')
        if x==y:c='f3e3ff' if x<5 else 'b075fc'
        if x+y==9:c='c89bff'
        if 3<=x<=6 and 3<=y<=6:c='fff6ff' if x<5 else 'd7cde8'
        if x in (0,9) or y in (0,9):c='7641ba' if x*y==0 else '360b98'
        atlas.putpixel((128+x,y),tuple(bytes.fromhex(c)))
atlas.save(here/'frame.png')
atlas.save(assets/'textures/block/portal_frame.png')
dirs=['down','up','north','south','west','east']
axes=[(1,-3,-2),(1,3,2),(-1,-2,-3),(1,-2,3),(3,-2,-1),(-3,-2,1)]
def make(masks,name,bb=False):
    elements=[]
    groups={k:[] for k in 'Frame Armor Brass Energy Crystal Vent Connector Corner'.split()}
    for face,(u,v,n),m in zip(dirs,axes,masks):
        def pos(x,y,z):
            p=[8]*3
            for i,t in [(u,x),(v,y),(n,32-z)]:p[abs(i)-1]=(t if i>0 else 32-t)/2
            return p
        def part(group,x,y,r,b,depth=0,end=2,uv=None,sides=False,angle=0):
            a,c=pos(x,y,depth),pos(r,b,end)
            off=[m%4*32,m//4*32]*2
            tex=[(o+t)/16 for o,t in zip(off,uv or (x,y,r,b))]
            faces={face:dict(uv=tex,texture='#all',cullface=face)}
            if sides:
                for j,k in enumerate(dirs):
                    if [2,2,3,3,1,1][j]!=abs(n):
                        faces[k]=dict(uv=[0.25,0.75,0.5,0.875],texture='#all',cullface=face)
            el={'from':list(map(min,a,c)),'to':list(map(max,a,c)),'faces':faces}
            origin=pos(16,16,0)
            if angle:el['rotation']=dict(angle=angle,axis='xyz'[abs(n)-1],origin=origin)
            if bb:
                key=uid(name+str(len(elements)))
                groups[group].append(key)
                for k in dirs:
                    f=faces.setdefault(k,dict(texture=None,uv=[0]*4))
                    if f['texture']:
                        f['texture']=0
                        f['uv']=[i*16 for i in f['uv']]
                rot=[0]*3
                rot[abs(n)-1]=angle
                el.update(type='cube',name=face+' '+group,uuid=key,origin=origin,rotation=rot,box_uv=False)
            elements.append(el)
        if m == 15:
            part("Frame",0,0,32,32)
        elif m in (1,2,4,5,8,10):
            if m in (5,1,4):
                part('Vent',0,0,14,32)
                part('Energy',14,0,18,32)
                part('Armor',18,0,32,32)
            else:
                part('Armor',0,0,32,14)
                part('Energy',0,14,32,18)
                part('Vent',0,18,32,32)
        else:
            part('Frame',0,0,32,32,1)
            for bounds in [(7,0,25,1),(7,31,25,32),(0,7,1,25),(31,7,32,25)]:part('Armor',*bounds,0,1,sides=True)
            for x in [0,25]:
                for y in [0,25]:
                    part('Corner',x,y,x+7,y+7,.25,1,sides=True)
                    i,j=(4 if x==0 else 25),(4 if y==0 else 25)
                    part('Brass',i,j,i+3,j+3,0,.25,sides=True)
            part('Connector',8,8,24,24,.65,1,sides=True)
            # Tangential bars. Inner edge limits the chord, avoiding intersections at mitres.
            for angle in (0,45):
                for bounds in [(12.5,5,19.5,7),(12.5,25,19.5,27),(5,12.5,7,19.5),(25,12.5,27,19.5)]:
                    part('Brass',*bounds,.35,1,sides=True,angle=angle)
            offx,offy=m%4*32,m//4*32
            part('Crystal',11,11,21,21,0,.65,[128-offx, -offy,138-offx,10-offy],True,45)
    if bb:
        out=[dict(name=g,uuid=uid(g),children=ids,origin=[8]*3) for g,ids in groups.items()]
        src='data:image/png;base64,'+base64.b64encode((here/'frame.png').read_bytes()).decode()
        save(here/(name+'.bbmodel'),dict(meta=dict(format_version='4.10',model_format='free',box_uv=False),name=name,resolution=dict(width=256,height=256),elements=elements,outliner=out,textures=[dict(name='frame.png',id='0',uuid=uid('tex'),source=src,internal=True,width=256,height=256,uv_width=256,uv_height=256)]))
    else:
        save(assets/('models/block/'+name+'.json'),dict(parent='minecraft:block/block',textures=dict(all='aeroportal:block/portal_frame',particle='#all'),elements=elements))
for i in range(16):make([i]*6,'portal_frame' if i==0 else 'frame_'+str(i))
for name,m in [('Hub',[10,10,0,0,5,5]),('Rail',[10,10,10,10,0,0]),('Elbow',[2,2,9,3,1,1]),('Standalone',[0]*6)]:make(m,name,True)
make([10,10,0,0,5,5],'frame_display')
save(assets/'models/item/portal_frame.json',dict(parent='aeroportal:block/frame_display',display=dict(gui=dict(rotation=[30,225,0],translation=[0,0,0],scale=[.62]*3))))
