import math, re
from shapely.geometry import box, Polygon
from shapely import affinity
from fontTools.ttLib import TTFont
from fontTools.pens.svgPathPen import SVGPathPen
from fontTools.pens.transformPen import TransformPen
from fontTools.pens.boundsPen import BoundsPen
from fontTools.misc.transform import Transform
OUT='/home/ranveergautam/notly/branding/notly/final/'
MAG,TUR,INK,PAPER='#C2185B','#F2A007','#14101C','#F6F1EA'
f=TTFont('/home/ranveergautam/notly/app/src/main/res/font/yatra_one.ttf'); gs=f.getGlyphSet(); cm=f.getBestCmap()
def rrect(x,y,w,h,r,ang,cx,cy):
    p=box(x+r,y+r,x+w-r,y+h-r).buffer(r,quad_segs=12)
    return affinity.rotate(p,ang,origin=(cx,cy))
def poly_d(g):
    gs_=[g] if g.geom_type=='Polygon' else list(g.geoms); out=[]
    for p in gs_:
        for ring in [p.exterior,*p.interiors]:
            c=list(ring.coords)[:-1]; out.append('M'+' L'.join(f'{x:.1f},{y:.1f}' for x,y in c)+'Z')
    return ' '.join(out)
def symbol(gap, nsize, nshift=(-6,6)):
    back=rrect(66,40,150,150,14,9,141,115)
    front=rrect(44,60,156,156,14,-6,122,138)
    back_vis=back.difference(front.buffer(gap,quad_segs=12)).simplify(0.15)
    g=cm[ord('n')]; bp=BoundsPen(gs); gs[g].draw(bp); x0,y0,x1,y1=bp.bounds
    s=nsize/max(x1-x0,y1-y0)
    fit=Transform(s,0,0,-s,128-(x0+x1)/2*s,132+(y0+y1)/2*s)
    a=math.radians(-6); rot=Transform().translate(122,138).rotate(a).translate(-122,-138)
    m=rot.transform(Transform().translate(*nshift).transform(fit))
    sp=SVGPathPen(gs); gs[g].draw(TransformPen(sp,m)); nd=sp.getCommands()
    nd=re.sub(r'-?\d+\.\d+',lambda k:f'{float(k.group()):.2f}',nd)
    # recentre: bbox centre -> (128,124) (optical lift), scale to 208 wide
    u=back.union(front); bx0,by0,bx1,by1=u.bounds; k=208/max(bx1-bx0,by1-by0)
    tx=128-(bx0+bx1)/2*k; ty=124-(by0+by1)/2*k
    return f'<g transform="translate({tx:.2f},{ty:.2f}) scale({k:.4f})">', poly_d(back_vis), poly_d(front)+' '+nd
def sym_svg(name,gap,nsize,c1,c2,title='Notly'):
    g,b,fr=symbol(gap,nsize)
    open(OUT+name,'w').write(f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 256 256"><title>{title}</title>{g}<path fill="{c2}" d="{b}"/><path fill="{c1}" fill-rule="evenodd" d="{fr}"/></g></svg>')
    return g,b,fr
G=sym_svg('notly-symbol.svg',6,118,MAG,TUR)
sym_svg('notly-symbol-small.svg',10,128,MAG,TUR)
sym_svg('notly-symbol-ink.svg',6,118,INK,INK)
# wordmark
x=0; bp=BoundsPen(gs); parts=[]
for ch in 'notly':
    g=cm[ord(ch)]; gs[g].draw(TransformPen(bp,(1,0,0,1,x,0)))
    sp=SVGPathPen(gs); gs[g].draw(TransformPen(sp,(1,0,0,-1,x,0))); parts.append(sp.getCommands()); x+=f['hmtx'][g][0]-20
wx0,wy0,wx1,wy1=bp.bounds
wd=re.sub(r'-?\d+\.\d+',lambda k:f'{float(k.group()):.1f}',' '.join(parts))
# x-height of 'n' for lockup sizing
XH=488  # n top in font units ≈ x-height
def wm_group(color,h_xh,X,baseline):
    s=h_xh/XH; return f'<path fill="{color}" transform="translate({X-wx0*s:.2f},{baseline:.2f}) scale({s:.4f})" d="{wd}"/>', (wx1-wx0)*s
ww=(wx1-wx0)/(wy1-wy0)*192
p,_=wm_group(INK,192*XH/(wy1-wy0),32,32+wy1*192/(wy1-wy0))
open(OUT+'notly-wordmark.svg','w').write(f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {ww+64:.0f} 256"><title>Notly</title>{p}</svg>')
g,b,fr=G
def lock(name,color_sym=(MAG,TUR),wc=INK,stacked=False):
    c1,c2=color_sym; sym=f'{g}<path fill="{c2}" d="{b}"/><path fill="{c1}" fill-rule="evenodd" d="{fr}"/></g>'
    if not stacked:
        # symbol 256 tall; x-height = 0.5 of symbol height -> 104 units, baseline aligned to symbol optical centre
        p,w=wm_group(wc,104,248,124+52)
        W=248+w+16; body=f'<g>{sym}</g>{p}'; vb=f'0 0 {W:.0f} 256'
    else:
        p,w=wm_group(wc,72,0,0); W=max(256,w+32)
        p,w=wm_group(wc,72,(W-w)/2,256+88)
        body=f'<g transform="translate({(W-256)/2:.1f},0)">{sym}</g>{p}'; vb=f'0 0 {W:.0f} 380'
    open(OUT+name,'w').write(f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="{vb}"><title>Notly</title>{body}</svg>')
lock('notly-horizontal.svg'); lock('notly-stacked.svg',stacked=True)
lock('notly-horizontal-reversed.svg',wc=PAPER)
lock('notly-horizontal-ink.svg',(INK,INK))
