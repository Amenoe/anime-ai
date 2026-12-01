package com.animeai.rag;

import java.util.Map;

/** 一条可被向量检索的完整语义单元（番剧简介不做切分）。 */
public record KnowledgeDocument(long subjectId, String text, Map<String, Object> payload) {}
