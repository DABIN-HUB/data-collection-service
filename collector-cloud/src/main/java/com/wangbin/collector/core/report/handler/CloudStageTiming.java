package com.wangbin.collector.core.report.handler;

import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.Outcome;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.Stage;
import com.wangbin.collector.core.collector.runtime.AcquisitionRuntimeTracker;
import com.wangbin.collector.core.collector.runtime.AcquisitionRuntimeTracker.StageObservation;
import com.wangbin.collector.core.collector.scheduler.CollectionTaskGuard;
import com.wangbin.collector.core.report.model.ReportData;
import com.wangbin.collector.core.report.model.ReportData.AcquisitionSource;
import org.eclipse.paho.mqttv5.client.IMqttToken;
import org.eclipse.paho.mqttv5.client.MqttActionListener;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** 每次实际发布或业务确认等待各持有一组原代次句柄，不持有报文或设备上下文。 */
final class CloudStageTiming implements MqttActionListener {
    private final List<StageObservation> observations;
    private final long started = System.nanoTime();
    private final AtomicBoolean finished = new AtomicBoolean();

    private CloudStageTiming(List<StageObservation> observations) {
        this.observations = observations;
    }

    static CloudStageTiming begin(AcquisitionRuntimeTracker tracker, CollectionTaskGuard guard,
                                  ReportData data, Stage stage) {
        if (tracker == null || guard == null || data == null || data.acquisitionSources().isEmpty()) return null;
        List<StageObservation> observations = new ArrayList<>();
        for (AcquisitionSource source : data.acquisitionSources()) {
            try {
                if (!guard.runtimeId().equals(source.runtimeId())) continue;
                StageObservation observation = tracker.beginStage(source.localDeviceId(), source.generation(), stage);
                if (observation != null) observations.add(observation);
            } catch (RuntimeException unavailable) {
                // 单个设备缺少观测能力不影响其他成员或本轮投递。
            }
        }
        return observations.isEmpty() ? null : new CloudStageTiming(observations);
    }

    void finish(Outcome outcome) {
        if (!finished.compareAndSet(false, true)) return;
        long elapsed = System.nanoTime() - started;
        for (StageObservation observation : observations) {
            try {
                observation.finish(outcome, elapsed, -1L);
            } catch (RuntimeException unavailable) {
                // 诊断失败不能触发业务重试，也不能改变原确认结果。
            }
        }
    }

    /** 不等待令牌的发布只由客户端实际完成回调结算，提交返回并非发送完成。 */
    @Override
    public void onSuccess(IMqttToken token) {
        finish(Outcome.COMPLETED);
    }

    @Override
    public void onFailure(IMqttToken token, Throwable failure) {
        finish(Outcome.FAILED);
    }
}
