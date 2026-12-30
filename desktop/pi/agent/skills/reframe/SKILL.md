---
name: reframe
description: "Teach the expert words for what the user is building, borrow concepts from neighboring fields that solved the same shape of problem, and rewrite the spec or RFC with them. Use when asked to reframe a problem or before drafting a design doc."
disable-model-invocation: true
---

# Reframe

Teach the user the expert vocabulary for what they are building. Start from their own files, code, and description, not a summary.

If their description could name more than one problem, first list the two or three problems it could be, each with the one term that names it and the observable sign that tells it apart from the others. Then teach the words for the most likely one and state why you picked it.

1. **Rank 8 to 12 terms** by how much each would change what gets built. For each term give:
   - the word and its meaning in one plain sentence,
   - the exact part of their description or code it names,
   - one real project, paper, or system that uses it that way, with a link,
   - what that word lets them ask an agent or Worker for.
2. **Borrow from 2 or 3 neighboring fields** that solved the same shape of problem under other names. For each, say what carries over, **where the analogy breaks**, and which terms come back.
3. **Name what they did not mention** but should care about (failure modes, invariants, or boundary costs).
4. **Rewrite their description** using the new terms.

Verify every citation before including it (confirm the source actually uses the term that way). Cut any citation you cannot confirm. No padding.
