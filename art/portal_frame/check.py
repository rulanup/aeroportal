"""Orthographic UV and transformed cube preview. Run with Pillow and NumPy."""
from pathlib import Path
import json,base64,io
import numpy as np
from PIL import Image
root=Path(__file__).parent
axes=dict(down=(1,-3,-2),up=(1,3,2),north=(-1,-2,-3),south=(1,-2,3),west=(3,-2,-1),east=(-3,-2,1))
def axis(i):
    return np.eye(3)[abs(i)-1]*np.sign(i)
def read(name):
    model=json.loads((root/(name+'.bbmodel')).read_text())
    tex=Image.open(io.BytesIO(base64.b64decode(model['textures'][0]['source'].split(',')[1])))
    assert tex.convert('RGBA').getchannel('A').getextrema()==(255,255)
    triangles=[]
    for cube in model['elements']:
        assert cube['type']=='cube'
        lo,hi=np.array(cube['from']),np.array(cube['to'])
        o=np.array(cube['origin'])
        rot=np.eye(3)
        for i,a in enumerate(cube['rotation']):
            if a:
                c,s=np.cos(np.radians(a)),np.sin(np.radians(a))
                rot=np.roll(np.roll([[1,0,0],[0,c,-s],[0,s,c]],i,0),i,1)
        for key,face in cube['faces'].items():
            if face['texture']==None:continue
            uv=np.array(face['uv'])
            assert uv.min()>=0 and uv.max()<=tex.width and (uv[2:]>uv[:2]).all()
            u,v,n=map(axis,axes[key])
            points=np.array([(lo+hi+(hi-lo)*(n+x*u+y*v))/2 for x,y in [(-1,-1),(1,-1),(-1,1)]])
            pts=(points-o)@rot.T+o
            assert pts.min()>=0 and pts.max()<=16
            triangles.append((pts-8,rot@n,uv))
    print(name,len(model['elements']),len(triangles))
    return triangles,np.asarray(tex)
def render(model,direction,size,up=(0,1,0)):
    faces,tex=model
    z=np.array(direction)/np.linalg.norm(direction)
    x=np.cross(up,z)
    x/=np.linalg.norm(x)
    y=np.cross(x,z)
    mat=np.array([x,y,z]).T*size/27
    img=np.full((size,size,3),[25,30,49],np.uint8)
    depth=np.full((size,size),-1000.)
    for pts,n,uv in faces:
        if n@z<1e-6:continue
        p=pts@mat+size/2
        a,b,c=p
        corners=np.vstack((p,b+c-a))
        l,t=np.floor(corners.min(0)[:2]).astype(int)
        r,h=np.ceil(corners.max(0)[:2]).astype(int)
        yy,xx=np.mgrid[t:h,l:r]
        q=np.stack((xx+.5-a[0],yy+.5-a[1]),axis=-1)@np.linalg.inv((p[1:]-a)[:,:2])
        d=a[2]+q@(p[1:]-a)[:,2]
        sel=(q.min(2)>=0)&(q.max(2)<1)&(d>depth[yy,xx])
        u,v=(uv[:2]+q[sel]*(uv[2:]-uv[:2])).astype(int).T
        depth[yy[sel],xx[sel]]=d[sel]
        img[yy[sel],xx[sel]]=tex[v,u]*(.8+.17*n[1]+.09*n[2])
    return Image.fromarray(img)
render(read('Standalone'),(1,.6,2),720).save(root/'solo.png')
sheet=Image.new('RGB',(1200,1200))
for row,name in enumerate(['Hub','Rail','Elbow']):
    m=read(name)
    for col,d in enumerate([(1,.65,2),(-1,1,-2),(2,-1,1)]):
        sheet.paste(render(m,d,400),(col*400,row*400))
sheet.save(root/'angles.png')
sheet=Image.new('RGB',(1200,800))
for i,(u,v,n) in enumerate(axes.values()):
    sheet.paste(render(m,axis(n),400,-axis(v)),(i%3*400,i//3*400))
sheet.save(root/'ortho.png')
