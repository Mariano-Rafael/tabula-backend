package com.tabula.tabula_backend.integration.controller;

import com.tabula.tabula_backend.integration.dto.SentimentDtos.ScoreRequest;
import com.tabula.tabula_backend.integration.dto.SentimentDtos.SentimentView;
import com.tabula.tabula_backend.integration.service.SentimentService;
import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class SentimentController {
    private final SentimentService service;

    public SentimentController(SentimentService service) {
        this.service = service;
    }

    @PostMapping("/score")
    public SentimentView score(@Valid @RequestBody ScoreRequest input) {
        return service.score(input.text());
    }
}
