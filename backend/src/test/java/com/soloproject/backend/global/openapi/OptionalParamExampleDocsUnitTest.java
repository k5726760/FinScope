package com.soloproject.backend.global.openapi;

import static org.assertj.core.api.Assertions.assertThat;

import com.soloproject.backend.importbatch.ImportController;
import com.soloproject.backend.transaction.TransactionController;
import io.swagger.v3.oas.annotations.Parameter;
import java.lang.reflect.Method;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * 선택 파라미터의 고정 example 제거 (2026-12-04 P6-7d 개선 F9). Spring 컨텍스트·DB 없이 컨트롤러 어노테이션만 읽는다.
 * Swagger UI가 Try it out 입력 칸에 example을 미리 채워, 비워 둘 의도인 선택 파라미터(거래 목록 category, DOMESTIC_CARD 업로드의
 * exchangeRate)가 값과 함께 전송되던 문제. 예시는 설명 문구로 옮기고, 필수 여부·바인딩 이름은 바꾸지 않는다.
 */
class OptionalParamExampleDocsUnitTest {

    private record Doc(String where, Parameter parameter, RequestParam param) {
    }

    private static Doc param(Class<?> controller, String methodName, String name) {
        Method m = Arrays.stream(controller.getDeclaredMethods()).filter(x -> x.getName().equals(methodName))
                .findFirst().orElseThrow(() -> new AssertionError("no method " + methodName));
        for (java.lang.reflect.Parameter p : m.getParameters()) {
            RequestParam rp = p.getAnnotation(RequestParam.class);
            String bound = rp == null ? null : (!rp.value().isEmpty() ? rp.value() : !rp.name().isEmpty() ? rp.name() : p.getName());
            if (rp != null && name.equals(bound)) {
                return new Doc(controller.getSimpleName() + "." + methodName + "." + name, p.getAnnotation(Parameter.class), rp);
            }
        }
        throw new AssertionError("no @RequestParam " + name + " on " + methodName);
    }

    private static void assertNoExample(Doc d) {
        assertThat(d.parameter()).as(d.where()).isNotNull();
        assertThat(d.parameter().example()).as(d.where()).isEmpty();
        assertThat(d.parameter().examples()).as(d.where()).isEmpty();
        assertThat(d.parameter().schema().example()).as(d.where()).isEmpty();
        assertThat(d.param().required()).as(d.where()).isFalse();   // 선택 파라미터 그대로
    }

    @Test
    void transactionListCategoryHasNoFixedExample() {
        Doc d = param(TransactionController.class, "list", "category");
        assertNoExample(d);
        assertThat(d.parameter().description()).contains("(예: Groceries)");
    }

    @Test
    void importExchangeRateHasNoFixedExample() {
        Doc d = param(ImportController.class, "upload", "exchangeRate");
        assertNoExample(d);
        assertThat(d.parameter().description()).contains("(예: 1345").contains("KAGGLE_SAMPLE이면 필수").contains("DOMESTIC_CARD면 보내지 않는다");
    }
}
