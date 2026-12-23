Kaktüs Farm (Fabric 1.21.6)

Hazırlık
 1) Alanın zemini (200x200 vs.) hazır olsun; zemin blokları tam blok olmalı.
 2) Bir yere 3 sandık koy: kum sandığı, kaktüs sandığı, ip sandığı (içleri dolu).
 3) Uçuşu aç (çift zıpla).

Komutlar (sohbete yazmaz, sonuç ekranda görünür)
 /kaktus kose        : zemin bloğuna bakarak 1. köşe
 /kaktus karsi       : zemin bloğuna bakarak karşı köşe
 /kaktus sandik kum  : kum sandığına bakarak yaz   (kaktus | ip için aynı)
 /kaktus yukseklik 40: kat sayısı
 /kaktus hiz 1-3     : yerleştirme hızı
 /kaktus basla       : başlat  (Y tuşu da başlatır/durdurur)
 /kaktus durdur
 /kaktus sifirla     : ilerlemeyi sıfırla (kaldığı yerden devam eder, sıfırlamazsan)
 /kaktus durum

Düzen (dikey 4'lük döngü): E hücre: kum, kaktüs, boş, ip   O hücre: ip, kum, kaktüs, boş (2 kat kaymış)
Her katta önce kum ve kaktüs, sonra ipler yerleştirilir. Her kat bitince eksik blok var mı diye bir tur daha bakar.
Malzeme bitince ilgili sandığa uçar, 10 stack alır, kaldığı yere döner. Sandık boşsa durur.
İlerleme config/kaktus.txt içinde saklanır.
