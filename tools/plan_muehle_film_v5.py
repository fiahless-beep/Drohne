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
H=(-23,-16); ZH=-4.0      # Haupthaus, Mitte der Fassade
E=(-8,-8);  ZE=-2.0       # Ensemble: zwischen Haus und Pool
wps=[]; clips=[]
def look(x,y,h,t,zt):
    yaw=math.degrees(math.atan2(t[0]-x,t[1]-y))%360
    return round(yaw), round(-math.degrees(math.atan2(h-zt, math.hypot(t[0]-x,t[1]-y))))
def P(x,y,h,**kw):
    p=xy(x,y); wps.append({"lat":round(p[0],6),"lon":round(p[1],6),"h":round(h,1),"photo":False,**kw})
def clip(name, pts, t=None, zt=0, pitch=None, yaw=None):
    i0=len(wps)
    for k,(x,y,h) in enumerate(pts):
        if t: yw,pt=look(x,y,h,t,zt)
        else: yw,pt=yaw,pitch
        if pitch is not None: pt=pitch
        kw=dict(yaw=yw,pitch=pt)
        if k==0: kw.update(video='start',hover=2)
        if k==len(pts)-1: kw.update(video='stop',hover=1)
        P(x,y,h,**kw)
    clips.append((name,i0,len(wps)-1,[w['pitch'] for w in wps[i0:]]))
def ray(t,zt,brg,d,ang): # Punkt in Richtung brg vom Ziel, Abstand d, gleicher Blickwinkel ang
    return (t[0]+d*math.sin(math.radians(brg)), t[1]+d*math.cos(math.radians(brg)), zt+d*math.tan(math.radians(ang)))
# 1 Rocket über Haus und Pool
clip('1 Rocket', [(-8,-13,17),(-8,-3,85)], pitch=-90, yaw=0)
# 2 Hausbogen: nah um die Westseite des Hauses, von Norden nach Westen
R=34; HK=13
clip('2 Hausbogen', [(H[0]+R*math.sin(math.radians(b)), H[1]+R*math.cos(math.radians(b)), HK) for b in (345,315,285,258)], t=H, zt=ZH)
# 3 Rückzug über den Fluss: vom Haus weg auf den Westhang steigen, Haus bleibt in der Bildmitte, dahinter Pool, Mühle und Felder
clip('3 Rueckzug Fluss', [ray(H,ZH,272,52,17), ray(H,ZH,272,85,17), ray(H,ZH,272,118,17), ray(H,ZH,272,150,17)], t=H, zt=ZH)
x,y,h=ray(H,ZH,272,164,17); yw,pt=look(x,y,h,H,ZH); P(x,y,h,yaw=yw,pitch=pt,photo=True,hover=1)
# 4 Panorama: hoher Bogen ums ganze Grundstück von Westen über Süden nach Südosten, Sonne im Rücken
RP=85; HP=45
clip('4 Panorama', [(E[0]+RP*math.sin(math.radians(b)), E[1]+RP*math.cos(math.radians(b)), HP) for b in (250,230,210,190,170,150)], t=E, zt=ZE)
b=140; x,y,h=E[0]+RP*math.sin(math.radians(b)), E[1]+RP*math.cos(math.radians(b)), HP; yw,pt=look(x,y,h,E,ZE); P(x,y,h,yaw=yw,pitch=pt,photo=True,hover=1)
TR=30
pts=[(START,TR)]+[((w['lat'],w['lon']),w['h']) for w in wps]+[(START,TR)]
tot=0; worst=1e9; t=0
for i,((a,ha),(b_,hb)) in enumerate(zip(pts,pts[1:])):
    d=dist(a,b_); nn=max(1,int(d/2)); m=1e9
    for k in range(nn+1):
        q=(a[0]+(b_[0]-a[0])*k/nn, a[1]+(b_[1]-a[1])*k/nn); hh=ha+(hb-ha)*k/nn
        m=min(m,hh-surf(q,5))
    L=math.hypot(d,hb-ha); tot+=L; t+=L/4; worst=min(worst,m)
    X,Y=toxy(b_)
    print(f"{i:2d} {d:5.0f} m h {ha:>5}→{hb:<5} Abstand {m:5.1f} nach ({X:5.0f},{Y:5.0f})", file=sys.stderr)
    assert d>=9, 'Abschnitt zu kurz'
t+=sum(w.get('hover',0)+(3 if w['photo'] else 0) for w in wps)+60
for n,i0,i1,pt in clips:
    L=sum(math.hypot(dist((wps[k]['lat'],wps[k]['lon']),(wps[k+1]['lat'],wps[k+1]['lon'])),wps[k+1]['h']-wps[k]['h']) for k in range(i0,i1))
    print(f"{n}: {L:.0f} m, {L/4:.0f} s, Neigung {pt[:i1-i0+1]}", file=sys.stderr)
print(f"Strecke {tot:.0f} m, ~{t/60:.1f} min, kleinster Abstand {worst:.1f} m", file=sys.stderr)
assert worst>=10
hp=xy(*H)
plan={"name":"Muehle Film V5","beschreibung":"Vier Kamerafahrten über das ganze Grundstück, dazu zwei Fotos. 1 Rocket: senkrecht über Haus und Pool von 17 auf 85 m. 2 Hausbogen: nah um die Westseite des Haupthauses, 13 m hoch. 3 Rueckzug Fluss: vom Haus weg über den Fluss auf den Westhang steigen, Haus bleibt in der Bildmitte, dahinter Pool, Mühle und Felder. 4 Panorama: hoher Bogen ums ganze Grundstück von Westen über Süden nach Südosten, 85 m Abstand, 45 m hoch, Sonne im Rücken. Gegen DGT-LiDAR 2024 geprüft: überall mindestens 10 m über Boden, Bäumen und Dächern. Hinderniserkennung für diesen Flug aus (Felix 3.12.), Drohne im Blick behalten. Nur bei Tageslicht.",
 "speed":4,"rcLost":"goHome","transitHoehe":TR,"hinderniserkennung":"aus","start":{"lat":START[0],"lon":START[1]},"ziel":{"lat":round(hp[0],6),"lon":round(hp[1],6),"h":0},"waypoints":wps}
json.dump(plan,open(sys.argv[1],'w'),ensure_ascii=False,indent=1)
