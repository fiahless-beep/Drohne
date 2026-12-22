"""Molenende Poço do Bispo (Marvila): Test des niedrigen Heimflugs und Vermessung rund um die Mole. Felix' Pin vom 22.12.2026.
Höhen über dem Molendeck, das rund 3,5 m über dem Wasser liegt: höchstens 24 m. Schiffe, Masten und Kräne fehlen im Höhenmodell.
Auf der Südmole steht im Luftbild ein Kran mit rund 55 m langem Schatten: dort nicht hin, südlichste Linie bleibt gut 90 m davor.
Aufruf aus dem Repo-Ordner: python3 tools/plan_molenende.py (schreibt vier JSON-Dateien nach plaene/)."""
import math,json
LA,LO=38.739874,-9.099342;KY=110540;KX=111320*math.cos(math.radians(LA));AX=math.radians(25);H=24
def ll(n,e):return round(LA+n/KY,6),round(LO+e/KX,6)
def W(n,e,h,yaw,pitch,photo=True,hover=0):
  la,lo=ll(n,e);return dict(lat=la,lon=lo,h=h,photo=photo,yaw=yaw%360,pitch=pitch,hover=hover)
def save(f,name,text,speed,w):
  json.dump(dict(name=name,beschreibung=text,speed=speed,rcLost='continue',transitHoehe=H,hinderniserkennung='aus',start=dict(lat=LA,lon=LO),waypoints=w),open('plaene/'+f,'w'),ensure_ascii=False,indent=1)
save('molenende-test-v1.json','Molenende Test V1','Erst dieser Test, dann die Vermessung: auf 24 m, 75 m nach Osten über das Wasser, dort auf 17 m und 40 s schweben. In dieser Zeit STOP drücken: Die Drohne muss auf 24 m steigen, nicht höher, und auf dieser Höhe heimfliegen. Ohne STOP kommt sie von selbst zurück. Nur bei Tageslicht.',2,
  [W(0,25,H,90,-30,hover=5),W(0,75,17,90,-30,hover=40),W(0,25,H,90,-30,photo=False)])
k=[]
for i in range(9):  # Kreis um 60 m östlich, Radius 20 m, Beginn auf der Molenseite, Blick zur Mitte
  t=math.radians(270+45*i);k.append(W(20*math.cos(t),60+20*math.sin(t),H,math.degrees(t)+180,-40,photo=i<8))
save('molenende-kreis-v1.json','Molenende Kreis V1','Zweiter kleiner Testflug nach bestandenem Molenende Test V1: ein Kreis mit 20 m Radius auf 24 m über dem offenen Wasser, 60 m östlich der Mole, 8 Fotos, dann von selbst zurück. Nur bei Tageslicht.',3,k)
def bahnen(liste,von,bis,schritt):  # liste: (Abstand quer zur Mole, Blickrichtung oder None = senkrecht, Neigung)
  w=[]
  for i,(o,yaw,pitch) in enumerate(liste):
    ss=list(range(von,bis+1,schritt));ss=ss if i%2==0 else ss[::-1]
    for s in ss:w.append(W(s*math.cos(AX)-o*math.sin(AX),s*math.sin(AX)+o*math.cos(AX),H,25 if yaw is None else yaw,-90 if yaw is None else pitch))
  return w
# V3 nach Gegenprüfung: V2 lag zur Hälfte über Wasser, die Schiffe liegen 95 bis 180 m längs der Mole, 10 bis 55 m östlich der Achse
A=bahnen([(-50,115,-27),(-15,None,0),(-5,None,0),(5,None,0),(15,None,0),(50,295,-27)],-20,100,8)
B=bahnen([(12,None,0),(21,None,0),(30,None,0),(39,None,0),(48,None,0),(75,295,-29)],78,190,7)
for f,seite,w in (('a','die Mole, von oben und schräg von beiden Seiten',A),('b','die Schiffe nordöstlich an der Mole, von oben und schräg von der Flussseite',B)):
  save(f'molenende-vermessung-v3{f}.json',f'Molenende Vermessung V3 {f.upper()}',f'Akku {"1" if f=="a" else "2"} von 2: {seite}. Sechs Bahnen auf 24 m. Nur bei Tageslicht, Akku mindestens 95 %, Böen höchstens 8 m/s, Selbsttest Kompass ok, nur nach bestandenem Kreis. Vorher prüfen: kein Mast und kein Kran höher als 15 m unter den Bahnen, niemand auf der Mole darunter.',4,w)
  print(f,len(w),round(sum(math.dist(((p["lat"])*KY,p["lon"]*KX),(q["lat"]*KY,q["lon"]*KX)) for p,q in zip(w,w[1:]))),round(min(math.hypot((q["lat"]-LA)*KY+140,(q["lon"]-LO)*KX+80) for q in w)),round(max(math.hypot((q["lat"]-LA)*KY,(q["lon"]-LO)*KX) for q in w)))
