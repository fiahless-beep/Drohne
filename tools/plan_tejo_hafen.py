"""NICHT FLUGFERTIG (Prüfung 22.12.2026): Der gerade Heimweg vom Südende führt nur 17 bis 28 m vor der Kaikante entlang, dort stehen Kräne und Schiffe, die im
Höhenmodell fehlen. Vor einem Flug: Höhen vor Ort messen, Sperrzone setzen oder Startplatz bzw. Südende ändern.
ENTWURF, nicht geflogen: Vermessung und Film am Hafen Marvila (Tejo), nur über Wasser. Vor einem Flug: AAN-Genehmigung, Zone prüfen, braucht mindestens Build 188 mit plan/Tiefflug.kt (sonst Transit 30 m und Heimflug 88 m).
Höhen gelten über dem Molendeck, das rund 3,5 m über dem Wasser liegt, bei Ebbe mehr: deshalb höchstens HMAX = 24 m, also unter 30 m über Wasser.
Aufruf aus dem Repo-Ordner: python3 tools/plan_tejo_hafen.py (schreibt zwei JSON-Dateien in den aktuellen Ordner)."""
import struct,math,json,numpy as np
b=open('app/src/main/assets/hoehen.bin','rb').read()
lat0,lon0,dlat,dlon,rows,cols=struct.unpack("<ddddii",b[4:44]);n=rows*cols
T=np.frombuffer(b[44:44+2*n],"<i2").reshape(rows,cols)/10;S=np.frombuffer(b[44+2*n:44+4*n],"<i2").reshape(rows,cols)/10
HMAX=24
START=(38.73985,-9.09943); A=(38.73796,-9.10022)
ky=111200;kx=111320*math.cos(math.radians(38.738))
u=(-math.cos(math.radians(24)),-math.sin(math.radians(24)));nn=(-math.sin(math.radians(24)),math.cos(math.radians(24))) # (N,E): suedwaerts, vom Kai weg
def Q(s,o):return(A[0]+(u[0]*s+nn[0]*o)/ky,A[1]+(u[1]*s+nn[1]*o)/kx)
cell=lambda p:(int((lat0-p[0])/dlat),int((p[1]-lon0)/dlon))
G=float(T[cell(START)]);print('Boden Start',G,'Oberfl',float(S[cell(START)]))
def surf(p,rad):
  r,c=cell(p);k=int(rad/4.4)+1;return float(S[r-k:r+k+1,c-k:c+k+1].max())-G
def dist(a,c):return math.hypot((a[0]-c[0])*ky,(a[1]-c[1])*kx)
def brg(a,c):return math.degrees(math.atan2((c[1]-a[1])*kx,(c[0]-a[0])*ky))%360
print('Oberflaeche Pierkopf Sued',[round(surf(Q(s,-12),8),1) for s in(-126,-100,-60,-20)])
def W(p,h,yaw,pitch,**k):return dict(lat=round(p[0],6),lon=round(p[1],6),h=round(min(h,HMAX),1),photo=k.pop('photo',False),yaw=round(yaw%360,1),pitch=round(pitch,1),**k)
def pack(name,desc,wps,speed):
  P=dict(name=name,beschreibung=desc,speed=speed,rcLost='continue',transitHoehe=HMAX,hinderniserkennung='aus',start=dict(lat=START[0],lon=START[1]),waypoints=wps)
  pts=[(START,HMAX)]+[((w['lat'],w['lon']),w['h']) for w in wps];pts=[pts[0],(pts[1][0],HMAX)]+pts[1:]+[(pts[-1][0],HMAX),(START,HMAX)]
  worst=99;L=0
  for (a,ha),(c,hc) in zip(pts,pts[1:]):
    d=dist(a,c);L+=d;m=max(1,int(d/2))
    for i in range(m+1):
      t=i/m;p=(a[0]+(c[0]-a[0])*t,a[1]+(c[1]-a[1])*t);worst=min(worst,ha+(hc-ha)*t-surf(p,20))
  ph=sum(w['photo'] for w in wps);hv=sum(w.get('hover',0) for w in wps)
  print(name,len(wps),'Punkte',ph,'Fotos',round(L),'m',round((L/speed+ph*6+hv+25)/60,1),'min; min Abstand Oberfl. 20 m Umkreis',round(worst,1),'max weg',round(max(dist(START,(w['lat'],w['lon'])) for w in wps)),'max h',max(w['h'] for w in wps))
  o0=(START[0]-A[0])*ky*nn[0]+(START[1]-A[1])*kx*nn[1]
  off=lambda p:(p[0]-A[0])*ky*nn[0]+(p[1]-A[1])*kx*nn[1]
  along=lambda p:(p[0]-A[0])*ky*u[0]+(p[1]-A[1])*kx*u[1]
  heim=min((off((w['lat']+(START[0]-w['lat'])*i/50,w['lon']+(START[1]-w['lon'])*i/50)),j) for j,w in enumerate(wps) for i in range(51) if along((w['lat']+(START[0]-w['lat'])*i/50,w['lon']+(START[1]-w['lon'])*i/50))>-60)
  print('  Heimwege: kleinster Abstand zur Kaikante',round(heim[0]),'m ab Punkt',heim[1]+1,'(Startplatz selbst',round(o0),'m)','ACHTUNG, zu nah' if heim[0]<50 else '')
  json.dump(P,open(name.lower().replace(' ','-')+'.json','w'),ensure_ascii=False,indent=1);return P
CAM=294
# Vermessung
v=[]
for s in range(-110,211,14):v.append(W(Q(s,55),18,CAM,-12,photo=True,hover=0))
for i,s in enumerate(range(210,-111,-14)):v.append(W(Q(s,70),HMAX,CAM+(22 if i%2 else -22),-22,photo=True,hover=0))
P1=pack('Tejo Hafen Vermessung V1','Akku 1, Vermessung des Hafengeländes vom Wasser aus: zwei Bahnen vor der Kaikante, 55 m und 70 m entfernt, auf 18 m und 24 m Höhe über dem Start, Kamera schräg auf Kai, Halle, Schiff und Silos. Nie über Kai oder Schiff, weil dort Kräne stehen, die im Höhenmodell fehlen. Start auf dem Molenkopf Poço do Bispo.',v,4)
# Video (Sonne ca. 238 Grad, tief)
w=[]
def clip(L):
  L[0].update(video='start',hover=2);L[-1].update(video='stop',hover=1);w.extend(L)
aim=lambda p,s,o:brg(p,Q(s,o))
clip([W(Q(s,60),h,214,p) for s,h,p in((-108,12,-2),(-95,15,-4),(-80,20,-7),(-60,25,-10))])                       # Aufsteigen, Blick den Kai hinunter
clip([W(Q(s,62),20-s*.02,250,-7) for s in(-45,0,45,90,135,180,210)])                                            # Gleiten nach Sueden, Silos gegen die Sonne
L=[]
for i in range(9):                                                                                             # Bogen um Schiff und Halle
  a=math.radians(-52+i*13);s=60-0+95*math.sin(-a);o=95*math.cos(a)-5;p=Q(s,o);L.append(W(p,14+i*1.3,aim(p,60,-10),-6-i*.7))
clip(L)
clip([W(Q(s,o),h,aim(Q(s,o),40,-20),pt) for s,o,h,pt in((5,58,14,-5),(-10,95,16,-6),(-25,140,21,-6),(-40,190,26,-6))]) # Rueckzug auf den Fluss
P2=pack('Tejo Hafen Film V1','Akku 2, vier Kamerafahrten bei tiefer Sonne: 0 Aufsteigen am Kai, 1 Gleiten am Kai entlang nach Süden mit Silos gegen das Licht, 2 Bogen um Schiff und Halle, 3 Rückzug hinaus auf den Tejo. Immer über Wasser, mindestens 55 m vor der Kaikante. Start auf dem Molenkopf Poço do Bispo.',w,4)
