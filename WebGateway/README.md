# HRemote Web

Điều khiển máy tính đang chạy UltraViewer hoặc HRemote **ngay trên trình duyệt**,
không cần cài app trên thiết bị cầm điều khiển. HRemote Web là một máy chủ nhỏ
đặt trên NAS hoặc máy chủ của bạn: trình duyệt nói chuyện với nó, còn nó giữ phiên
UltraViewer (dùng chung lõi giao thức Rust của LinuxViewer) và gửi màn hình về
dưới dạng ảnh JPEG của những vùng vừa thay đổi.

> [!IMPORTANT]
> Thử nghiệm. Đây là dự án mã nguồn mở cá nhân, **không** phải sản phẩm chính
> thức của UltraViewer. Chỉ kết nối tới máy bạn được phép truy cập.

## Làm được gì

- Xem màn hình và điều khiển chuột, bàn phím (kể cả tổ hợp Ctrl, Alt, phím chức năng).
- Trên điện thoại và máy tính bảng: chạm để nhấp (ngón trượt nhẹ vẫn tính), nhấn
  giữ rồi thả để nhấp phải, nhấn giữ rồi rê để kéo, rê không giữ chỉ di con trỏ, hai
  ngón để cuộn, chụm để phóng to. Nút **Bàn phím** mở bàn phím ảo kèm thanh phím:
  Esc, Tab, Ctrl, Alt, Shift, Win, mũi tên, Del, F1–F12 (Ctrl rồi C là Ctrl+C).
- Chép chữ hai chiều: Ctrl+V (hoặc nút **Dán**) dán chữ đã chép trên thiết bị này
  sang máy kia; chữ chép ở máy kia được đưa về thiết bị này.
- Chọn hình **Nét** hoặc **Nhanh**, toàn màn hình.

Chưa có: chat, gửi file, âm thanh, hình dạng con trỏ của máy kia. Máy chủ có một
danh tính UltraViewer nên mỗi lúc chỉ chạy **một phiên**; phiên mới thay phiên cũ.

## Bảo mật

- Trang yêu cầu **mã truy cập** trước khi cho kết nối. Mã do bạn đặt
  (`HREMOTE_WEB_CODE`), hoặc được tạo ngẫu nhiên và lưu trong `data/access-code.txt`.
  Nhập sai 5 lần thì địa chỉ đó phải chờ 5 phút.
- Máy chủ chỉ nói HTTP. Khi đưa ra Internet, **bắt buộc** đặt nó sau một reverse
  proxy có HTTPS (DSM của Synology có sẵn): mật khẩu máy đối tác đi qua kết nối này.
- Mật khẩu máy đối tác không được lưu ở máy chủ lẫn trình duyệt.

## Cài trên Synology (Container Manager)

1. Tải `hremote-web.zip` ở trang
   [Releases](https://github.com/hientrannt/HMacViewer/releases/latest), giải nén.
   Chép thư mục `hremote-web` vào NAS, ví dụ `docker/hremote-web`.
2. Mở **Container Manager → Project → Create**. Đặt tên `hremote-web`, chọn thư mục
   vừa chép; DSM nhận file `compose.yaml` có sẵn. Bấm **Next** rồi **Done**.
3. Mở file `data/access-code.txt` trong thư mục đó để lấy mã truy cập.
4. Thử trong mạng nhà: mở `http://<địa chỉ NAS>:8787`.

Đưa ra Internet với tên miền riêng (ví dụ `web.example.com`):

1. Tạo bản ghi DNS cho tên miền trỏ về địa chỉ Internet của nhà bạn (bản ghi A, hoặc
   CNAME tới tên DDNS của Synology), và mở cổng 443 trên router về NAS.
2. **Control Panel → Login Portal → Advanced → Reverse Proxy → Create**: nguồn
   `HTTPS`, tên máy `web.example.com`, cổng `443`; đích `HTTP`, `localhost`, cổng
   `8787`. Ở thẻ **Custom Header** bấm **Create → WebSocket**.
3. **Control Panel → Security → Certificate → Add**: xin chứng chỉ Let's Encrypt
   cho tên miền, rồi ở **Settings** gán chứng chỉ đó cho mục reverse proxy vừa tạo.

Cập nhật: chép đè các file trong thư mục bằng bản mới, rồi **Project → Action →
Build** (hoặc Stop rồi Start). Thư mục `data` giữ danh tính và mã truy cập.

## Thiết lập

| Biến môi trường | Mặc định | Ý nghĩa |
| --- | --- | --- |
| `HREMOTE_WEB_LISTEN` | `0.0.0.0:8787` | Địa chỉ lắng nghe |
| `HREMOTE_WEB_DATA` | `data` | Thư mục lưu danh tính UltraViewer và mã truy cập |
| `HREMOTE_WEB_CODE` | (trống) | Mã truy cập; để trống thì tự tạo trong `access-code.txt` |

## Kiểm tra bảo mật của UltraViewer

Máy chủ UltraViewer đôi khi yêu cầu một danh tính mới qua bước kiểm tra bảo mật.
Khi đó trang đăng nhập báo và đưa liên kết tới trang kiểm tra; bản này **chưa**
nhận được kết quả kiểm tra từ trình duyệt nên chưa hoàn tất bước đó được.

## Build và thử

```sh
cd WebGateway
cargo test
cargo run -- --demo        # màn hình mẫu tại http://localhost:8787, không cần máy khác
scripts/package_web.sh     # (từ gốc repo) bản tĩnh x86-64 và ARM64 trong dist/web/
```

`cargo run --example test_host` chạy một "máy bị điều khiển" mẫu: nó đăng ký với
UltraViewer, in ID và mật khẩu, tự chấp nhận kết nối, và vẽ lại những gì máy điều
khiển gửi tới. Dùng nó để thử trọn vòng mà không cần máy thứ hai.
