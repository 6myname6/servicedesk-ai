import http from './http'

/**
 * 上传附件到服务端（当前实现为腾讯云 COS）。
 *
 * @param {File} file 文件对象
 * @param {string} [bizType='TICKET'] 业务类型 TICKET / KB
 * @returns {Promise<{id: number, fileName: string, fileUrl: string, fileSize: number, mimeType: string}>} 附件信息
 */
export function uploadFile(file, bizType = 'TICKET') {
  const form = new FormData()
  form.append('file', file)
  form.append('bizType', bizType)
  // 不手动设置 Content-Type：浏览器需要自动补 multipart boundary
  return http.post('/files', form, { timeout: 60000 })
}

/**
 * 删除附件。
 *
 * <p>用于建单页移除已上传图片时清理文件；失败由调用方决定是否提示。</p>
 *
 * @param {number} id 附件 ID
 * @returns {Promise<void>}
 */
export function deleteFile(id) {
  return http.delete(`/files/${id}`, { silent: true })
}
