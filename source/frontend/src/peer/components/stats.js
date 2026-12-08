import { UI, bytes } from '../../shared/ui.js';

export function roomStatCards(room, files = [], requests = []) {
  const member = room.mine || room.membership === 'APPROVED';
  const fileCount = member ? files.length : room.files || 0;
  const approvedCount = files.filter((f) => f.status === 'APPROVED').length;
  const onlineFiles = files.filter((f) => f.sources > 0).length;
  const totalBytes = files.reduce((sum, f) => sum + (f.manifest?.size || 0), 0);
  const roleNote = room.mine
    ? 'Bạn là chủ phòng'
    : room.membership === 'APPROVED'
      ? 'Bạn là thành viên'
      : room.membership === 'PENDING'
        ? 'Đang chờ duyệt vào phòng'
        : 'Chưa tham gia phòng';
  return (
    UI.stat(
      'FILE TRONG PHÒNG',
      fileCount,
      member ? `${approvedCount} file đã duyệt` : 'Chỉ hiện với thành viên',
    ) +
    UI.stat('THÀNH VIÊN PHÒNG', room.members || 0, roleNote, true) +
    UI.stat(
      'DUNG LƯỢNG PHÒNG',
      member ? bytes(totalBytes) : '—',
      member ? `${onlineFiles} file có nguồn online` : 'Vào phòng để xem chi tiết',
    ) +
    (room.mine
      ? UI.stat('YÊU CẦU CHỜ DUYỆT', requests.length, 'Chờ chủ phòng duyệt')
      : UI.stat(
          'BẢO MẬT PHÒNG',
          room.hasPassword ? 'Có mật khẩu' : 'Mở',
          `Mã phòng ${room.id}`,
        ))
  );
}

export function statCards(state) {
  let jobs = state.jobs || [],
    library = state.library || [];
  return (
    UI.stat(
      'FILE TRONG THƯ VIỆN',
      library.filter((e) => e.complete).length,
      'Lưu trên thiết bị này',
    ) +
    UI.stat(
      'PHIÊN ĐANG HOẠT ĐỘNG',
      jobs.filter((j) => ['DOWNLOADING', 'WAITING'].includes(j.status)).length,
      'Tối đa 2 file đồng thời',
      true,
    ) +
    UI.stat(
      'DỮ LIỆU ĐÃ NHẬN',
      bytes(jobs.reduce((n, j) => n + j.bytes, 0)),
      'Tổng phần đã xác minh',
    ) +
    UI.stat('DỮ LIỆU ĐÃ GỬI', bytes(state.uploaded), 'Trong lần chạy peer này')
  );
}
