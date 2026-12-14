package io.webvisitor.fetcher.classifier.domain;

import io.webvisitor.contracts.enums.CompressionType;
import io.webvisitor.fetcher.http.domain.FetchRequest;
import io.webvisitor.fetcher.http.domain.FetchResponse;

public interface ResponseClassifierPort {

    ClassificationOutcome classifyAndHandle(
            FetchRequest request,
            FetchResponse response,
            boolean dedupEnabled,
            CompressionType compressionType
    );

    record ClassificationOutcome(
            ResponseClassification classification,
            boolean dispatchedToParser
            ) {

    }
}


        
        
        
