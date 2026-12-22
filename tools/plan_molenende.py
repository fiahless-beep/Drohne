"""Molenende Poço do Bispo (Marvila): Test des niedrigen Heimflugs und Vermessung rund um die Mole. Felix' Pin vom 22.12.2026.
Höhen über dem Molendeck, das rund 3,5 m über dem Wasser liegt: höchstens 24 m. Schiffe, Masten und Kräne fehlen im Höhenmodell.
Auf der Südmole steht im Luftbild ein Kran mit rund 55 m langem Schatten: dort nicht hin, südlichste Linie bleibt gut 90 m davor.
Aufruf aus dem Repo-Ordner: python3 tools/plan_molenende.py (schreibt zwei JSON-Dateien nach plaene/)."""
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
w=[]
for i,o in enumerate((-60,-40,-20,0,20,40,60)):
  ss=list(range(-20,171,14));ss=ss if i%2==0 else ss[::-1]
  yaw,pitch={-60:(115,-50),60:(295,-50)}.get(o,(25,-90))
  for s in ss:w.append(W(s*math.cos(AX)-o*math.sin(AX),s*math.sin(AX)+o*math.cos(AX),H,yaw,pitch))
save('molenende-vermessung-v1.json','Molenende Vermessung V1','Vermessung rund um das Molenende: sieben Bahnen entlang der Mole auf 24 m, von der Westseite des Hafenbeckens bis über die Schiffe östlich der Mole. Fünf Bahnen senkrecht nach unten, die beiden äußeren schräg zur Mitte. Erst nach dem Test, nur bei Tageslicht. Vorher prüfen: kein Mast und kein Kran höher als 15 m im Fluggebiet.',4,w)
print(len(w))
