package com.resumeagent.casework;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public class CaseNotFoundException extends ResponseStatusException {

    public CaseNotFoundException() {
        super(HttpStatus.NOT_FOUND, "工作台或简历版本不存在。");
    }
}
