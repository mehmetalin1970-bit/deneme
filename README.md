# Deneme

CloudStream eklentilerini ana depodan bağımsız geliştirmek ve test etmek için kullanılan deneme deposu.

## Yayın ilkeleri

- Yeni sağlayıcılar ve eklentiler önce bu depoda denenir.
- Eklentilerin manifest, indirme bağlantısı ve CloudStream içindeki temel işlevleri kontrol edilir.
- Testi geçmeyen eklentiler ana depoya aktarılmaz.
- TurkSinema-Plus ana deposuna aktarım yalnızca kullanıcı onayıyla yapılır.

## DDizi

- Site: https://www.ddizi.tel/
- Eklenti: DDizi
- İçerik türü: Dizi
- Derleme: GitHub Actions ile `.cs3` paketi oluşturulur ve `builds` dalına yayımlanır.
- Kaynak kod, JustSadY tarafından geliştirilen Cloudstream-Lykia deposundaki DDizi eklentisi temel alınarak eklenmiştir.
- Kaynak kod GPL-3.0 lisansı kapsamındadır; lisans metni depoda `LICENSE` dosyasında bulunur.

## CloudStream depo adresi

`https://raw.githubusercontent.com/mehmetalin1970-bit/deneme/main/repo.json`

DDizi paketi derlenip yayımlandıktan sonra eklenti listesinde görünecektir.
