import math, struct, numpy as np
b = open('/home/user/drohne/app/src/main/assets/hoehen_muehle.bin','rb').read()
lat0, lon0, dlat, dlon, rows, cols = struct.unpack('<ddddii', b[4:44]); n = rows*cols
T = np.frombuffer(b[44:44+2*n],'<i2').reshape(rows,cols)/10
S = np.frombuffer(b[44+2*n:44+4*n],'<i2').reshape(rows,cols)/10
START=(38.901381,-9.388113); POOL=(38.901734,-9.388308); G0=88.2
ky=111200; kx=111320*math.cos(math.radians(POOL[0]))
def xy(x,y): return (POOL[0]+y/ky, POOL[1]+x/kx)
def toxy(p): return ((p[1]-POOL[1])*kx,(p[0]-POOL[0])*ky)
def surf(p,rad=5,A=S):
    r=int((lat0-p[0])/dlat); c=int((p[1]-lon0)/dlon); k=int(rad/2.2)+1
    return float(A[r-k:r+k+1,c-k:c+k+1].max())-G0
def dist(a,b): return math.hypot((a[0]-b[0])*ky,(a[1]-b[1])*kx)
def legmax(a,b,rad=5):
    nn=max(1,int(dist(a,b)/2)); return max(surf((a[0]+(b[0]-a[0])*i/nn,a[1]+(b[1]-a[1])*i/nn),rad) for i in range(nn+1))
import json, math, sys
ZT = float(T[int((lat0-POOL[0])/dlat), int((POOL[1]-lon0)/dlon)]) - G0 + 1   # Zielhöhe: Poolrand
wps=[]; clips=[]
def P(x,y,h,**kw):
    p=xy(x,y); w=dict(lat=round(p[0],6),lon=round(p[1],6),h=h,**{"photo":False,**kw}); wps.append(w); return w
def pit(x,y,h): return round(-math.degrees(math.atan2(h-ZT, math.hypot(x,y))))
def clip(name, pts, pitch=None, yaw=None):
    i0=len(wps)
    mx,my,mh = pts[len(pts)//2]
    pt = pitch if pitch is not None else pit(mx,my,mh)
    for k,(x,y,h) in enumerate(pts):
        kw=dict(pitch=pt)
        if yaw is not None: kw['yaw']=yaw
        if k==0: kw.update(video='start',hover=2)
        if k==len(pts)-1: kw.update(video='stop',hover=1)
        P(x,y,h,**kw)
    clips.append((name,i0,len(wps)-1,pt))
def arc(r,b0,b1,step,h): return [(r*math.sin(math.radians(b)), r*math.cos(math.radians(b)), h) for b in range(b0,b1+1,step)]
# 1 Slide Süd: seitlich an der Südseite entlang, Sonne im Rücken
clip('1 Slide Sued', [(-40,-70,13),(2,-70,13),(45,-70,13)])
P(88,-42,30,photo=True,hover=1)
# 2 Tiefflug Ost: über das Feld auf die Mühle zu
clip('2 Tiefflug Ost', [(125,-8,20),(85,-6,18),(48,-5,16)])
P(18,-12,25)
# 3 Halbkreis West: tief und nah um Pool und Haus
clip('3 Halbkreis West', arc(30,200,350,25,15))
# 4 Rocket: senkrecht nach unten schauend über dem Pool hochschießen
clip('4 Rocket', [(0,-5,17),(0,5,80)], pitch=-90, yaw=0)
P(12,14,50,photo=True,hover=1)
# 5 Rückzug: vom Pool weg nach Nordosten steigen, Anwesen wird klein
clip('5 Rueckzug', [(26,24,22),(60,56,38),(98,92,55)])
P(110,104,58,photo=True,hover=1)
TR=30
pts=[(START,TR)]+[((w['lat'],w['lon']),w['h']) for w in wps]+[(START,TR)]
tot=0; worst=1e9; t=0
for i,((a,ha),(b_,hb)) in enumerate(zip(pts,pts[1:])):
    d=dist(a,b_); nn=max(1,int(d/2)); m=1e9; m0=1e9
    for k in range(nn+1):
        q=(a[0]+(b_[0]-a[0])*k/nn, a[1]+(b_[1]-a[1])*k/nn); h=ha+(hb-ha)*k/nn
        m=min(m,h-surf(q,5)); m0=min(m0,h-surf(q,0))
    L=math.hypot(d,hb-ha); tot+=L; t+=L/4; worst=min(worst,m)
    x,y=toxy(b_)
    print(f"{i:2d} {d:5.0f} m h {ha:>3}→{hb:<3} Abstand r5 {m:5.1f}  Linie {m0:5.1f}  nach ({x:5.0f},{y:5.0f}) Start-Abstand {dist(b_,START):4.0f}", file=sys.stderr)
    assert d>=9, 'Abschnitt zu kurz'
t+=sum(w.get('hover',0)+(3 if w['photo'] else 0) for w in wps)+60
for n,i0,i1,pt in clips:
    L=sum(math.hypot(dist((wps[k]['lat'],wps[k]['lon']),(wps[k+1]['lat'],wps[k+1]['lon'])),wps[k+1]['h']-wps[k]['h']) for k in range(i0,i1))
    print(f"{n}: {L:.0f} m, {L/4:.0f} s, Neigung {pt}°", file=sys.stderr)
print(f"Strecke {tot:.0f} m, ~{t/60:.1f} min, kleinster Abstand {worst:.1f} m, Zielhöhe {ZT:.1f}", file=sys.stderr)
assert worst>=10
plan={"name":"Muehle Film V4","beschreibung":"Fünf kurze Kamerafahrten für einen Einminüter, dazu drei Fotos. 1 Slide Sued: seitlich in 13 m an der Südseite entlang. 2 Tiefflug Ost: über das Feld auf die Mühle zu, 20 auf 16 m. 3 Halbkreis West: nah um Pool und Haus, Radius 30 m, 15 m hoch. 4 Rocket: Kamera senkrecht nach unten, über dem Pool von 17 auf 80 m. 5 Rueckzug: nach Nordosten weg und auf 55 m steigen. Gegen DGT-LiDAR 2024 geprüft: überall mindestens 10 m über Boden, Bäumen und Dächern. Start auf dem Parkplatz vor dem Tor. Hinderniserkennung für diesen Flug aus (Felix 3.12.), Drohne im Blick behalten. Nur bei Tageslicht.",
 "speed":4,"rcLost":"goHome","transitHoehe":TR,"hinderniserkennung":"aus","start":{"lat":START[0],"lon":START[1]},"ziel":{"lat":POOL[0],"lon":POOL[1],"h":round(ZT,1)},"waypoints":wps}
json.dump(plan,open(sys.argv[1],'w'),ensure_ascii=False,indent=1)
