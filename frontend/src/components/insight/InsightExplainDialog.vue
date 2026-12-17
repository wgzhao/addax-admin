<template>
  <v-dialog v-model="open" max-width="720">
    <v-card>
      <v-card-title class="font-weight-medium">数据洞察口径说明</v-card-title>
      <v-card-text class="insight-explain">
        <p>
          <strong>时间窗口</strong>：所有面板统一以业务日期为准，默认取业务日期往前 15 天；
          自定义区间同样按业务日期。页面顶部显示本次窗口的起止日期。
        </p>
        <p>
          <strong>有效表</strong>：采集源启用、表未停采（status ≠
          X）、未退役。停采/退役/源停用的表不参与判定； 停采后可从采集表列表的「已停采」范围恢复。
        </p>
        <p><strong>每日口径</strong>：同一天多次执行只取最新一条统计记录。</p>
        <p>
          <strong>阈值归属</strong>：低变化率、高变化率、耗时变动率和最少记录天数按采集源配置，
          在「采集源管理 → 编辑 → 数据质量阈值」中维护；留空使用平台默认（2% / 40% / 40% / 2 天）。
        </p>
        <p>
          <strong>订阅与对账</strong>：日报/周报由「告警配置」中的 DAILY 规则订阅；
          对账历史与手动重跑在采集表详情的「对账」页签，洞察只负责发现失败。
        </p>
        <p>
          <strong>无变化</strong>：窗口内每日记录数的最大值等于最小值且大于
          0。静态天数从最近一次记录数变化算出， 回看 180
          天；超过回看范围时按创建日期计算。「无变化天数」筛选只影响本类异常。
        </p>
        <p>
          <strong>低/高变化</strong>：变化率 =（窗口内最大记录数 − 最小记录数）÷
          最小记录数。低变化为大于 0 且低于阈值，
          高变化为高于阈值；本页展示的是窗口极差，不是相邻日环比。
        </p>
        <p>
          <strong>空采</strong>：窗口内至少有一天记录数为 0；「空采天数」是该窗口内 0 行日的数量。
          全部为 0 与间歇性 0 行都会计入，且与「无变化」互斥。
        </p>
        <p>
          <strong>缺采</strong>：按采集源所属日历推导应采日期（自然日 / 工作日 /
          交易日）；应采日期从表创建日期起算， 窗口内没有统计记录即为缺失。实采天数 = 应采天数 −
          缺失天数。已判缺采的表只计缺采，
          不会在其他异常中重复出现——趋势类判断只看了它实际采到的日期，容易把"停止产出"误判成"无变化"。
        </p>
        <p>
          <strong>停采</strong
          >：仅停止后续自动调度，定义与历史数据保留；批量停采会跳过无采集源操作权限、
          正在采集或等待调度的表，停采后可立即撤销。
        </p>
        <p>
          <strong>忽略</strong>：只隐藏指定异常类型的提醒，不改变采集；到期后自动恢复提醒。
          维表长期稳定、上游月底才更新等已知情况适合忽略；源端数据不再需要采集时用停采。
        </p>
        <p>
          <strong>对账失败</strong>：窗口内最近一次对账结果为 FAIL 的表。失败天数按业务日期去重，
          最大差异取错误行数；它与缺采可以同时出现，因为对账断言的是读取与写入是否一致。
        </p>
        <p>
          <strong>趋势</strong
          >：窗口内每日记录数（耗时异常面板显示耗时）；断开的线段表示当天没有统计记录。
        </p>
      </v-card-text>
      <v-card-actions>
        <v-spacer />
        <v-btn variant="text" @click="open = false">关闭</v-btn>
      </v-card-actions>
    </v-card>
  </v-dialog>
</template>

<script setup lang="ts">
  const open = defineModel<boolean>({ default: false });
</script>

<style scoped>
  .insight-explain p {
    margin: 0 0 10px;
    font-size: 13px;
    line-height: 1.7;
  }
</style>
