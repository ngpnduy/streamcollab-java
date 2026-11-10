# Đóng góp Member 4 — File transfer và congestion control

Base để tích hợp: `881a0372c7ca86f82d9013e71fe46d3204060005` trên `main`.
Đây là phần module và kiểm thử để bàn giao tích hợp, không phải tuyên bố hoàn tất
luồng truyền file qua browser/HTTP hoặc congestion control production.

## Nội dung thay đổi

- Thêm package `client.files`: vòng đời offer/accept/reject/cancel, staging,
  chia/ghép chunk, SHA-256, snapshot, timeout và cleanup.
- Thêm adapter ReliableTransport với giới hạn send, retry backpressure và quản lý
  stream; dùng codec chung, không tạo consumer receive riêng.
- Thêm FileFailure với enum mã lỗi; phân biệt lỗi server với thao tác hủy của người dùng.
- Giới hạn task trước khi submit virtual thread; khóa riêng từng transfer để I/O
  không giữ khóa admission chung. Cùng transfer vẫn tuần tự hóa state và disk I/O.
- Thêm SessionStorage với owner lock và root lock: khởi tạo, reaping và close được
  phối hợp giữa thread/process; root guard được giữ lại để không đổi inode lock.
- Thêm AimdController theo TransportFeedback: slow start, AIMD, pacing, recovery,
  ACK muộn và reset, dùng riêng cho mỗi peer.
- Thêm các suite test theo chức năng, script `scripts/test-member4.sh`, tài liệu
  bàn giao và báo cáo test. Chỉ cập nhật dòng Member 4 của README và liên kết docs.

## Điều chỉnh theo main mới

- Giữ nguyên tích hợp authenticated UDP, server/client provider và protocol của
  các member khác; không chép toàn bộ bản ZIP cũ lên main mới.
- Dùng sender_id đã có trong FileOfferBody/WireMapping. Test relay lấy sender từ
  dữ liệu giải mã thay vì truyền danh tính riêng từ fixture.
- Bổ sung hồi quy race SessionStorage: 200 lần khởi tạo theo nhóm 8 thread, cùng
  test JVM riêng giữ owner lock và cleanup sau khi process đó bị dừng.
- Không sửa schema chung, dependency, hay mã nguồn production của member khác.

## Bàn giao và giới hạn

- [Interface, mặc định và điểm tích hợp](member4-handoff.md).
- [Lệnh chạy, kết quả và phạm vi kiểm chứng](test-results/2026-11-10-member4.md).
- Agent còn cần route FILE, quản lý lifecycle, upload/download HTTP và ánh xạ event UI.
- ServerSessionProvider/ReliableUdpAdapter đã có controller factory; cần cấu hình
  AimdController và kiểm chứng mạng thật trước khi tuyên bố congestion hoạt động production.
- Không resume transfer sau reconnect; chưa kiểm thử Windows, hiệu năng/fairness
  nhiều máy, disk-full thực tế hay toàn bộ tổ hợp cancel/complete đồng thời.
