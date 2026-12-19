package com.bandyakama.controller;

import com.bandyakama.documentation.DocumentImport;
import com.bandyakama.documentation.DocumentationRepository;
import com.bandyakama.documentation.DocumentationRepository.DocumentSummary;
import com.bandyakama.documentation.DocumentationService;
import com.bandyakama.documentation.DocumentationService.FoundPassage;
import com.bandyakama.documentation.DocumentationService.ImportResult;
import com.bandyakama.security.ToolRegistrationGuard;
import com.bandyakama.security.UserTokenValidator;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/**
 * Documentation de l'assistant. Publier et retirer demandent la clé
 * d'administration, comme le catalogue ; chercher demande un utilisateur connecté.
 */
@RestController
@RequestMapping("/api/documentation")
public class DocumentationController {
    private final DocumentationService documentation;
    private final DocumentationRepository repository;
    private final ToolRegistrationGuard registrationGuard;
    private final UserTokenValidator userTokenValidator;

    public DocumentationController(
            DocumentationService documentation,
            DocumentationRepository repository,
            ToolRegistrationGuard registrationGuard,
            UserTokenValidator userTokenValidator
    ) {
        this.documentation = documentation;
        this.repository = repository;
        this.registrationGuard = registrationGuard;
        this.userTokenValidator = userTokenValidator;
    }

    @GetMapping("/recherche")
    public Map<String, List<FoundPassage>> search(
            @RequestHeader(name = "Authorization", required = false) String authorization,
            @RequestParam String question,
            @RequestParam(required = false) String domaine
    ) {
        userTokenValidator.requireValid(authorization);
        if (question.isBlank() || question.length() > 500) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "La question doit compter de 1 à 500 caractères.");
        }
        return Map.of("passages", documentation.search(question, domaine));
    }

    @GetMapping
    public List<DocumentSummary> list(
            @RequestHeader(name = "X-Bandy-Registration-Key", required = false) String suppliedKey
    ) {
        registrationGuard.requireAuthorized(suppliedKey);
        return repository.list();
    }

    @PutMapping("/{code}")
    public ImportResult publish(
            @PathVariable String code,
            @RequestHeader(name = "X-Bandy-Registration-Key", required = false) String suppliedKey,
            @Valid @RequestBody DocumentImport document
    ) {
        registrationGuard.requireAuthorized(suppliedKey);
        if (!code.matches("[a-z0-9-]{1,100}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Le code ne contient que des minuscules, des chiffres et des tirets.");
        }
        try {
            return documentation.publish(code, document);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        }
    }

    @DeleteMapping("/{code}")
    public void withdraw(
            @PathVariable String code,
            @RequestHeader(name = "X-Bandy-Registration-Key", required = false) String suppliedKey
    ) {
        registrationGuard.requireAuthorized(suppliedKey);
        if (!repository.withdraw(code)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }
}
