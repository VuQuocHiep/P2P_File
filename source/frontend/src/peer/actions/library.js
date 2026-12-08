import { $ } from '../../shared/dom.js';
import { UI } from '../../shared/ui.js';
import { peerApi } from '../api/index.js';

export function createLibraryActions({ model, data, requests, client = peerApi }) {
  async function upload(form) {
    const session = data.session;
    await requests.run('upload', async () => {
      $('#upload-status').textContent = 'Đang sao chép file, chia phần và tính SHA-256…';
      try {
        const formData = new FormData(form);
        const targetRoom = String(formData.get('roomId') || '').trim();
        const result =
          targetRoom && typeof client.uploadRoomFile === 'function'
            ? await client.uploadRoomFile(targetRoom, formData)
            : await client.upload(formData);
        if (session !== data.session || !model.snapshot?.user) return;
        UI.toast(result.message);
        form.reset();
        $('#upload-dialog').close();
        if (targetRoom) {
          model.tab = 'rooms';
          model.roomId = targetRoom;
          await data.loadRooms();
        } else {
          model.tab = 'library';
        }
        await data.poll();
      } finally {
        $('#upload-status').textContent = '';
      }
    });
  }

  async function sharing(id, enabled) {
    const session = data.session;
    await requests.run(`library:${id}`, async () => {
      const result = await client.sharing(id, enabled);
      if (session !== data.session || !model.snapshot?.user) return;
      UI.toast(result.message);
      await data.poll();
    });
  }

  return { upload, sharing };
}
