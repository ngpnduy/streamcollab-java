# Member 5 — test và diễn tập

Baseline: Member 3 commit 749ee0d. Ngày chuẩn bị: 2026-11-07.

> **Cập nhật 2026-11-20 — tài liệu lịch sử.** Trạng thái dưới đây là của ngày 07/11, trước khi tích hợp server thật.
> Hiện tại: UI04 (mất kết nối thật) và UI08 (file thật, so SHA-256) đã PASS trong `docs/test-results/2026-11-15-system-acceptance.md`;
> UI06 đã sửa (sender chỉ còn Cancel, có test `member5-offer.test.js`). UI giờ là bản chat của Member 2 (commit `e6ab172`);
> UI02 (bấm Send liên tục), UI09 (màn hình hẹp) và UI10 (chỉ dùng bàn phím) **chưa chạy lại** trên bản UI mới.
> Xem trạng thái hiện tại trong `docs/member5-manual-tests.md`.

## Kết quả có bằng chứng

Chạy lại hai file `member5-agent-api.test.js` và `member5-ui-copy.test.js`: 10 tests pass, 0 fail. Các test dùng fake fetch/VM, không chứng minh trình duyệt hoặc server thật. Bao gồm bootstrap token, thiếu token, preview tường minh, RESYNC_REQUIRED, retry giữ request ID, early receipt, lọc hội thoại và nhãn tiến độ.

Lần kiểm tra browser trước trên cùng commit đã xác nhận login, global/direct send, loại global khỏi direct view, token được xóa khỏi URL và file/presence bị khóa. Không chạy lại browser trong lần chuẩn bị bộ tài liệu này.

## Phiếu test tiếp theo

| ID | Thao tác | Kết quả mong đợi | Trạng thái |
|---|---|---|---|
| UI01 | Gửi global, direct B, direct C; đổi target | Direct chỉ chứa đúng cuộc trò chuyện; Recent activity của agent là danh sách tổng hợp | Unit PASS; browser direct đã kiểm tra trước |
| UI02 | Nhấn Send nhanh nhiều lần khi request còn pending | Chỉ một command; retry uncertain giữ cùng request ID | Retry unit PASS; rapid-click DOM NOT RUN |
| UI03 | Trả 409 RESYNC_REQUIRED từ fake event endpoint | Lấy snapshot mới và chỉ tiếp tục một chuỗi cursor | Unit PASS |
| UI04 | Mất kết nối thật rồi kết nối lại | Trạng thái đúng; không giữ operation treo | BLOCKED: chưa nối server thật |
| UI05 | Preview incoming: accept, decline; transfer active: cancel | Đúng terminal state, không có download khi cancel/reject | NOT RUN trong lần này |
| UI06 | Preview outgoing offer | Chỉ Cancel và điều khiển mô phỏng phản hồi từ xa | Known issue: vẫn có Decline cho sender |
| UI07 | So SEND với RECEIVE | acknowledged by server / received locally, có chữ simulated | Unit PASS |
| UI08 | File hợp lệ và file bị sửa byte | Chỉ file xác minh thành công mới download được | BLOCKED: file API 501 |
| UI09 | Desktop 1280px, mobile 390px; tên file dài, chat dài | Không tràn ngang; controls đọc và dùng được | NOT RUN độc lập trên máy này |
| UI10 | Chỉ dùng Tab, Shift+Tab, Enter, Space | Focus nhìn thấy, thứ tự hợp lý, file picker dùng được | NOT RUN |

Với UI09/UI10, lưu screenshot và ghi viewport, browser version, commit. Không dùng PASS từ unit test thay cho kiểm tra này. Với UI02, đếm command tại HTTP bridge hoặc fake transport, không chỉ đếm bubble.

## Dữ liệu thử

Chạy từ root: `node scripts/generate-member5-fixtures.cjs <chunk-size>`.

Script tạo thư mục riêng trong runtime/member5-fixtures, gồm file rỗng, một byte, UTF-8, binary, ba kích thước quanh biên chunk và 100 MiB. Manifest lưu size và SHA-256. Dữ liệu tạo theo mẫu cố định để tái tạo, không chứa thông tin cá nhân. Runtime đã được Git ignore.

Đã chạy thử generator với 1024 byte. Đây chỉ là tham số kiểm tra generator, chưa phải chunk size được nhóm chốt. Khi Member 1/4 xác nhận payload thực tế, chạy lại với giá trị đó. Không dùng 1200 trực tiếp làm số byte file vì header/tag cũng chiếm dung lượng packet.

Khi test file thật: so cả size và SHA-256 tại đích với manifest; checksum không khớp phải fail và không cung cấp download. File preview được tạo sẵn không chứng minh việc này.

## Bài nói khoảng hai phút

“Phần của mình gồm giao diện và kiểm thử hệ thống. Browser nhận thao tác người dùng và hiển thị trạng thái; Java agent quản lý socket, session và khóa mã hóa.

“Hiện UI đã gọi HTTP bridge của Java mock cho đăng nhập, chat, snapshot và events. Token được nhận từ fragment của URL khởi động rồi xóa khỏi thanh địa chỉ. Khi cursor hết hạn, UI tải snapshot mới trước khi tiếp tục nhận event.

“Một request được HTTP chấp nhận chưa có nghĩa server đã xử lý hoặc người nhận đã nhận. Tương tự, UDP ACK chỉ phản ánh mức transport; application receipt mới cho biết server acceptance hoặc recipient delivery. Các receipt trong bản mock hiện được mô phỏng.

“Với file, đủ 100% byte vẫn phải qua kiểm tra toàn vẹn trước khi hoàn tất. Phần này đang chờ file service nên giao diện hiện khóa các nút tương ứng. Mình đã chuẩn bị dữ liệu thử và manifest SHA-256 để đối chiếu khi tích hợp.

“Kết quả hiện tại chứng minh một số luồng UI/API và xử lý trạng thái. Kiểm tra mất gói, file thật và nhiều client sẽ được chạy sau khi các module kết nối với nhau.”

## Những điểm cần trao đổi từ hai báo cáo cũ

- Member 3: script LF trên Windows; incoming metadata GLOBAL/DIRECT; lỗi Java HttpClient trong môi trường máy này cần tái hiện ngoài phiên công cụ. 46/19 checks chưa được xác nhận độc lập trên máy này.
- Member 4: upload, offer metadata, tiến độ, checksum, cancel và cleanup/download.
- Member 5: sửa Decline sai vai trò, metadata offer, focus file picker và vị trí lỗi; bổ sung browser tests.
- Nhóm: README gốc còn ghi chưa có UI/tests; cần cập nhật theo milestone thực tế.

Báo cáo cũ ngày 06/11 mô tả preview cũ. Nhánh Member 3 đã xử lý adapter và một số lỗi; không xem toàn bộ finding cũ là còn nguyên. File service, presence và incoming routing vẫn mở.
