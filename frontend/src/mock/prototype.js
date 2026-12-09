/**
 * 前端原型示例数据。
 *
 * <p>仅服务于尚未提供后端接口的报表现（P-08，R-01 属 P1，本期保持占位）。
 * 工作台、工单、知识库、建单与 Agent 抽屉均已改为调用 {@code src/api/} 下的真实接口。</p>
 */

/**
 * 补零。
 *
 * @param {number} value 数字
 * @returns {string} 两位字符串
 */
function pad(value) {
  return String(value).padStart(2, '0')
}

/**
 * 生成最近 N 天的「MM-DD」标签，最后一项为今天。
 *
 * @param {number} days 天数
 * @returns {string[]} 日期标签，按时间正序
 */
function recentDayLabels(days) {
  const labels = []
  const today = new Date()
  for (let i = days - 1; i >= 0; i -= 1) {
    const date = new Date(today.getFullYear(), today.getMonth(), today.getDate() - i)
    labels.push(`${pad(date.getMonth() + 1)}-${pad(date.getDate())}`)
  }
  return labels
}

/**
 * 运营报表原型数据。
 *
 * @param {'today'|'7d'|'30d'|'custom'} range 时间范围
 * @returns {object} 报表 KPI、趋势、分类分布、工程师负载与故障 TopN
 */
export function demoReport(range = '7d') {
  const preset = {
    today: {
      kpis: [
        { key: 'sla', label: 'SLA 达成率', value: '100', unit: '%', delta: '12 / 12' },
        { key: 'response', label: '平均响应', value: '16', unit: '分钟', delta: '优于目标 14 分钟' },
        { key: 'resolve', label: '平均解决', value: '2.4', unit: '小时', delta: '优于目标 1.6 小时' },
        { key: 'total', label: '工单总量', value: '13', unit: '单', delta: '较昨日 +4' }
      ],
      trend: ['08:00', '10:00', '12:00', '14:00', '16:00', '18:00', '20:00', '22:00'].map(
        (label, index) => ({
          label,
          created: [1, 3, 2, 4, 1, 2, 0, 0][index],
          resolved: [0, 2, 1, 3, 2, 2, 1, 1][index]
        })
      )
    },
    '7d': {
      kpis: [
        { key: 'sla', label: 'SLA 达成率', value: '96.4', unit: '%', delta: '环比 +1.8%' },
        { key: 'response', label: '平均响应', value: '21', unit: '分钟', delta: '目标 30 分钟' },
        { key: 'resolve', label: '平均解决', value: '3.6', unit: '小时', delta: '目标 6 小时' },
        { key: 'total', label: '工单总量', value: '189', unit: '单', delta: '环比 +12.5%' }
      ],
      trend: recentDayLabels(7).map((label, index) => ({
        label,
        created: [18, 26, 21, 32, 27, 24, 19][index],
        resolved: [16, 23, 25, 29, 30, 22, 21][index]
      }))
    },
    '30d': {
      kpis: [
        { key: 'sla', label: 'SLA 达成率', value: '94.1', unit: '%', delta: '环比 -0.6%' },
        { key: 'response', label: '平均响应', value: '24', unit: '分钟', delta: '目标 30 分钟' },
        { key: 'resolve', label: '平均解决', value: '4.2', unit: '小时', delta: '目标 6 小时' },
        { key: 'total', label: '工单总量', value: '726', unit: '单', delta: '环比 +8.2%' }
      ],
      trend: ['11-01', '11-04', '11-07', '11-10', '11-13', '11-16', '11-19', '11-21'].map(
        (label, index) => ({
          label,
          created: [68, 74, 61, 82, 70, 76, 65, 71][index],
          resolved: [62, 71, 66, 78, 73, 72, 70, 68][index]
        })
      )
    }
  }

  const data = preset[range] || preset['7d']

  return {
    ...data,
    categories: [
      { label: '硬件故障', value: 62 },
      { label: '软件故障', value: 41 },
      { label: '耗材更换', value: 28 },
      { label: '安装调试', value: 19 },
      { label: '投诉建议', value: 12 },
      { label: '其他', value: 9 }
    ],
    engineers: [
      { name: '陈立', team: '华东一线支持组', total: 32, avgHours: '3.1', slaRate: '98.2' },
      { name: '王敏', team: '华东一线支持组', total: 28, avgHours: '3.8', slaRate: '96.4' },
      { name: '刘海', team: '华南现场服务组', total: 24, avgHours: '4.2', slaRate: '95.1' },
      { name: '赵磊', team: '华北现场服务组', total: 19, avgHours: '4.6', slaRate: '93.7' }
    ],
    topFaults: [
      { model: 'Zebra DS2208 扫码枪', count: 14, customers: 5, trend: '+3' },
      { model: 'HP LaserJet M404dn', count: 11, customers: 7, trend: '+1' },
      { model: 'Lenovo ThinkPad T14', count: 9, customers: 6, trend: '0' },
      { model: 'Honeywell 1450g 扫码枪', count: 7, customers: 3, trend: '+2' },
      { model: 'Dell U2723QE 显示器', count: 5, customers: 4, trend: '-1' }
    ]
  }
}
