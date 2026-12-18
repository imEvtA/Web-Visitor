package io.webvisitor.fetcher.classifier.domain;

import io.webvisitor.contracts.enums.CompressionType;
import io.webvisitor.fetcher.http.domain.FetchRequest;
import io.webvisitor.fetcher.http.domain.FetchResponse;

import java.util.Set;

public interface ResponseClassifierPort {

    ClassificationOutcome classifyAndHandle(
            FetchRequest request,
            FetchResponse response,
            boolean dedupEnabled,
            CompressionType compressionType
    );

    default ClassificationOutcome classifyAndHandle(
            FetchRequest request,
            FetchResponse response,
            boolean dedupEnabled,
            CompressionType compressionType,
            String requestHash,
            Set<Integer> allowedHttpStatuses
    ) {
        return classifyAndHandle(request, response, dedupEnabled, compressionType);
    }

    record ClassificationOutcome(
            ResponseClassification classification,
            boolean dispatchedToParser
            ) {

    }
}


        
        
        
