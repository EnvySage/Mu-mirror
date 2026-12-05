package org.xianshen.mumirrorb.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.xianshen.mumirrorb.common.exception.BusinessException;
import org.xianshen.mumirrorb.discipline.DisciplineService;
import org.xianshen.mumirrorb.pojo.R;

import java.util.UUID;

@RestController
@RequestMapping("/discipline")
@RequiredArgsConstructor
public class DisciplineController {
    private final DisciplineService discipline;

    @GetMapping("/days/{date}")
    public R<DisciplineService.Day> day(Authentication auth, @PathVariable String date) {
        return R.ok(discipline.day(owner(auth), date));
    }

    @GetMapping("/brief")
    public R<DisciplineService.Brief> brief(Authentication auth,
                                            @RequestParam(required = false) String start,
                                            @RequestParam(required = false) String end) {
        return R.ok(discipline.brief(owner(auth), start, end));
    }

    @PostMapping("/items")
    public R<DisciplineService.Item> create(Authentication auth, @RequestBody DisciplineService.Create request) {
        return R.ok(discipline.create(owner(auth), request));
    }

    @PatchMapping("/days/{date}/items/{itemId}")
    public R<DisciplineService.Item> change(Authentication auth, @PathVariable String date, @PathVariable UUID itemId,
                                            @RequestBody DisciplineService.Change request) {
        return R.ok(discipline.change(owner(auth), DisciplineService.parseDate(date), itemId, request));
    }

    @PutMapping("/days/{date}/items/{itemId}/completion")
    public R<DisciplineService.Item> complete(Authentication auth, @PathVariable String date, @PathVariable UUID itemId,
                                              @RequestBody DisciplineService.Completion request) {
        return R.ok(discipline.complete(owner(auth), DisciplineService.parseDate(date), itemId,
                request.completed(), request.expectedVersion()));
    }

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<R<Void>> businessError(BusinessException error) {
        return ResponseEntity.status(error.getCode()).body(R.fail(error.getCode(), error.getMessage()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    public ResponseEntity<R<Void>> invalidRequest() {
        return ResponseEntity.badRequest().body(R.fail(400, "自律请求的日期、任务或参数无效"));
    }

    private static UUID owner(Authentication auth) {
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken)
            throw new BusinessException(401, "请先登录");
        try {
            return UUID.fromString(auth.getName());
        } catch (IllegalArgumentException e) {
            throw new BusinessException(401, "登录身份无效");
        }
    }
}
