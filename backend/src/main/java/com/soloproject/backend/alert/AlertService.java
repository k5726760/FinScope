package com.soloproject.backend.alert;

import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.alert.dto.AlertPage;
import com.soloproject.backend.alert.dto.AlertView;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;

import tools.jackson.databind.json.JsonMapper;

/**
 * 알림 목록·읽음 (API §6, P6-5). 알림 생성은 P5 writer({@code AnomalyAlertWriter}·{@code BudgetAlertWriter})가 하고 여기서는 하지 않는다.
 * 분석·예측·아웃박스·버전 카운터를 건드리지 않고 외부 HTTP도 부르지 않는다.
 */
@Service
public class AlertService {

    private static final Logger log = LoggerFactory.getLogger(AlertService.class);

    private final AlertRepository alerts;
    private final AlertViewMapper mapper;
    private final JsonMapper jsonMapper;

    public AlertService(AlertRepository alerts, AlertViewMapper mapper, JsonMapper jsonMapper) {
        this.alerts = alerts;
        this.mapper = mapper;
        this.jsonMapper = jsonMapper;
    }

    /**
     * {@code limit + 1}건을 읽어 다음 페이지 여부를 정한다(전체 COUNT 없음). 다음 커서는 실제로 돌려주는 마지막 항목의 키다.
     * 저장 데이터 오류 행은 건너뛰지 않고 {@code 500 INTERNAL_ERROR}로 끝낸다(로그에는 id·유형·키 이름만).
     */
    @Transactional(readOnly = true)
    public AlertPage list(long userId, boolean unreadOnly, int limit, String cursor) {
        AlertCursor.Key after = AlertCursor.decode(jsonMapper, cursor);
        List<AlertRepository.AlertRow> rows = alerts.listOwned(userId, unreadOnly,
                after == null ? null : after.createdAt(), after == null ? null : after.id(), limit + 1);
        boolean hasNext = rows.size() > limit;
        List<AlertRepository.AlertRow> page = hasNext ? rows.subList(0, limit) : rows;
        List<AlertView> items = new ArrayList<>(page.size());
        for (AlertRepository.AlertRow r : page) {
            try {
                items.add(mapper.toView(r));
            } catch (AlertViewMapper.StoredAlertException e) {
                log.error("Stored alert data error alertId={} alertType={} key={}", e.alertId(), e.alertType(), e.key());
                throw new ApiException(ErrorCode.INTERNAL_ERROR);
            }
        }
        String next = hasNext ? AlertCursor.encode(jsonMapper, page.getLast().createdAt(), page.getLast().id()) : null;
        return new AlertPage(items, next, hasNext);
    }

    /** 이미 읽은 알림도 성공(멱등). 0건 = 없는 알림 또는 다른 사용자의 알림 → 404 (존재 여부를 구분하지 않는다) */
    @Transactional
    public void markRead(long userId, long alertId) {
        if (alerts.markRead(userId, alertId) == 0) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
    }
}
