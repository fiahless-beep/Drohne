-- Privater Speicher für Flugdateien (Protokolle, verkleinerte Fotos, Standbilder). Nur der Server schreibt und liest (Service-Schlüssel).
-- Keine Policies auf storage.objects für diesen Eimer: anon und authenticated kommen nicht heran.
insert into storage.buckets (id, name, public, file_size_limit)
values ('skytac-fluege', 'skytac-fluege', false, 6000000)
on conflict (id) do nothing;
