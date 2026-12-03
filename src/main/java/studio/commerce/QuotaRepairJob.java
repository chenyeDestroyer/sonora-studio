package studio.commerce;

import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.handler.annotation.XxlJob;
import org.springframework.stereotype.Component;

@Component
class QuotaRepairJob {
    private final ActivityQuota quota;

    QuotaRepairJob(ActivityQuota quota) {
        this.quota = quota;
    }

    @XxlJob("sonoraRepairActivityQuota")
    public void run() {
        String parameter = XxlJobHelper.getJobParam();
        long activity;
        try {
            activity = Long.parseLong(parameter == null ? "" : parameter.strip());
            if (activity <= 0) throw new NumberFormatException();
        } catch (NumberFormatException invalid) {
            XxlJobHelper.handleFail("参数须为单个正整数活动 ID");
            return;
        }
        if (!quota.repair(activity)) {
            XxlJobHelper.handleFail("活动 " + activity + " 有处理中订单，已跳过。请等待订单对账完成后重试");
            return;
        }
        XxlJobHelper.handleSuccess("已按 MySQL 重建活动 " + activity + " 的 Redis 库存与参与记录");
    }
}
