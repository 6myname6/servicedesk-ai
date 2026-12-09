import http from './http'

/**
 * 知识文章接口，对应接口文档 6.1 - 6.7（K-01、K-02）。
 *
 * <p>全部接口仅主管与管理员可访问，前端只按角色隐藏入口，越权仍由后端返回 403。</p>
 */
export const kbApi = {
  /**
   * 分页查询文章，列表不返回正文。
   *
   * @param {{keyword?: string, category?: string, status?: string, page?: number, size?: number}} params 查询条件
   * @returns {Promise<{records: object[], total: number, curPage: number, pageSize: number, pages: number}>} 分页结果
   */
  page(params) {
    return http.get('/kb/articles', { params })
  },

  /**
   * 查询文章详情，含正文与失败原因。
   *
   * @param {number} id 文章 ID
   * @returns {Promise<object>} 文章详情，见接口文档附录 A.13
   */
  detail(id) {
    return http.get(`/kb/articles/${id}`)
  },

  /**
   * 新增手工文章，初始状态 PENDING。
   *
   * @param {{title: string, category?: string, content: string, source?: string}} payload 新增入参
   * @returns {Promise<object>} 新建文章
   */
  create(payload) {
    return http.post('/kb/articles', payload)
  },

  /**
   * 修改文章，保存后状态回到 PENDING。
   *
   * @param {number} id 文章 ID
   * @param {{title: string, category?: string, content: string, source?: string}} payload 修改入参
   * @returns {Promise<object>} 修改后的文章
   */
  update(id, payload) {
    return http.put(`/kb/articles/${id}`, payload)
  },

  /**
   * 删除文章及其分块，删除后不再被检索。
   *
   * @param {number} id 文章 ID
   * @returns {Promise<null>} 无返回数据
   */
  remove(id) {
    return http.delete(`/kb/articles/${id}`)
  },

  /**
   * 异步重建索引，重复触发由后端返回 409。
   *
   * @param {number} id 文章 ID
   * @returns {Promise<{articleId: number, status: string}>} 文章 ID 与 INDEXING 状态
   */
  rebuild(id) {
    return http.post(`/kb/articles/${id}/index`, null, { silent: true })
  },

  /**
   * 上传文档并入库，后端异步解析、分块与索引。
   *
   * @param {File} file 文档文件，支持 pdf / docx / md，不超过 20MB
   * @param {{title?: string, category?: string, source?: string}} meta 标题、分类与来源，均可空
   * @returns {Promise<object>} 文章，status=PARSING
   */
  upload(file, meta = {}) {
    const form = new FormData()
    form.append('file', file)
    if (meta.title) {
      form.append('title', meta.title)
    }
    if (meta.category) {
      form.append('category', meta.category)
    }
    if (meta.source) {
      form.append('source', meta.source)
    }
    // 不手动设置 Content-Type：浏览器需要自动补 multipart boundary
    return http.post('/kb/articles/upload', form, { timeout: 120000 })
  }
}
