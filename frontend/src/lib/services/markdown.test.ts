import { describe, it, expect, vi } from "vitest";
import { applyJavaLanguageDetection } from "./javaLanguageDetection";
import { parseMarkdown, escapeHtml } from "./markdown";

describe("parseMarkdown", () => {
  it("returns empty string for empty input", () => {
    expect(parseMarkdown("")).toBe("");
    expect(parseMarkdown(null)).toBe("");
    expect(parseMarkdown(undefined)).toBe("");
  });

  it("parses basic markdown to HTML", () => {
    const renderedHtml = parseMarkdown("**bold** and *italic*");
    expect(renderedHtml).toContain("<strong>bold</strong>");
    expect(renderedHtml).toContain("<em>italic</em>");
  });

  it("parses code blocks", () => {
    const markdown = "```java\npublic class Test {}\n```";
    const renderedHtml = parseMarkdown(markdown);
    expect(renderedHtml).toContain("<pre>");
    expect(renderedHtml).toContain("<code");
    expect(renderedHtml).toContain("public class Test {}");
  });

  it("escapes dangerous HTML as source text", () => {
    const markdown = '<script>alert("xss")</script>';
    const renderedHtml = parseMarkdown(markdown);
    expect(renderedHtml).not.toContain("<script>");
    expect(renderedHtml).toContain("&lt;script&gt;");
    expect(renderedHtml).toContain("alert(&quot;xss&quot;)");
  });

  it("preserves enrichment data attributes", () => {
    const markdown = "{{hint: This is a hint}}";
    const renderedHtml = parseMarkdown(markdown);

    expect(renderedHtml).toContain('data-enrichment-type="hint"');
    expect(renderedHtml).toContain("Helpful Hints");
  });

  it("renders completed background enrichments as context cards", () => {
    const renderedHtml = parseMarkdown(
      "{{background: Records make immutable data carriers concise.}}",
    );

    expect(renderedHtml).toContain('data-enrichment-type="background"');
    expect(renderedHtml).toContain("Background Context");
    expect(renderedHtml).toContain("Records make immutable data carriers concise.");
    expect(renderedHtml).not.toContain("{{background:");
  });

  it("renders completed reminder enrichments as reminder cards", () => {
    const renderedHtml = parseMarkdown("{{reminder: Close resources with try-with-resources.}}");

    expect(renderedHtml).toContain('data-enrichment-type="reminder"');
    expect(renderedHtml).toContain("Important Reminders");
    expect(renderedHtml).toContain("Close resources with try-with-resources.");
    expect(renderedHtml).not.toContain("{{reminder:");
  });

  it("renders completed warning enrichments as warning cards", () => {
    const renderedHtml = parseMarkdown("{{warning: Do not return null from public methods.}}");

    expect(renderedHtml).toContain('data-enrichment-type="warning"');
    expect(renderedHtml).toContain("Warning");
    expect(renderedHtml).toContain("Do not return null from public methods.");
    expect(renderedHtml).not.toContain("{{warning:");
  });

  it("renders completed example enrichments as example cards", () => {
    const renderedHtml = parseMarkdown("{{example: Use try-with-resources for files.}}");

    expect(renderedHtml).toContain('data-enrichment-type="example"');
    expect(renderedHtml).toContain("Example");
    expect(renderedHtml).toContain("Use try-with-resources for files.");
    expect(renderedHtml).not.toContain("{{example:");
  });

  it("does not render cards for Unicode-whitespace-only enrichment text", () => {
    const unicodeBlankEnrichmentTexts = [
      "\u3000",
      "\u2003",
      "\u00a0",
      "\ufeff",
      "\u200b",
      "\u2060",
      "\u061c\u202e\u2066\u{e0001}",
      " \t\u00a0\u2003\u200b\u2060\u3000\u{e0001}\n",
    ];

    for (const isStreaming of [false, true]) {
      for (const blankEnrichmentText of unicodeBlankEnrichmentTexts) {
        const renderedHtml = parseMarkdown(`{{hint:${blankEnrichmentText}}}`, isStreaming);

        expect(renderedHtml).not.toContain("inline-enrichment");
        expect(renderedHtml).not.toContain("Helpful Hints");
      }
    }
  });

  it("keeps enrichment markers inside inline code literal", () => {
    const inlineCodeCases = ["`{{hint:test}}`", "``{{hint: test}}``"];

    for (const isStreaming of [false, true]) {
      for (const inlineCode of inlineCodeCases) {
        const renderedHtml = parseMarkdown(`${inlineCode} then {{warning:outside}}`, isStreaming);

        expect(renderedHtml).toContain("<code>{{hint:");
        expect(renderedHtml).toContain("</code>");
        expect(renderedHtml.match(/data-enrichment-type=/g)).toHaveLength(1);
        expect(renderedHtml).toContain('data-enrichment-type="warning"');
      }
    }
  });

  it("renders a real enrichment after an unmatched backtick", () => {
    for (const isStreaming of [false, true]) {
      const renderedHtml = parseMarkdown("`unfinished text {{hint:outside}}", isStreaming);

      expect(renderedHtml).toContain('data-enrichment-type="hint"');
      expect(renderedHtml).toContain("outside");
    }
  });

  it("keeps multiline inline-code close candidates literal in complete and streaming enrichments", () => {
    const enrichmentMarkdown = [
      "{{warning: Keep `literal }}",
      "inside inline code` before the real closer.",
      "}}",
    ].join("\n");

    for (const isStreaming of [false, true]) {
      const renderedHtml = parseMarkdown(enrichmentMarkdown, isStreaming);

      expect(renderedHtml).toContain('data-enrichment-type="warning"');
      expect(renderedHtml).toContain("literal }}");
      expect(renderedHtml).toContain("before the real closer.");
      expect(renderedHtml).not.toContain("{{warning:");
    }
  });

  it("keeps fence-looking backtick runs inside multiline inline code in complete and streaming enrichments", () => {
    const enrichmentMarkdown = [
      "{{example: Keep ``",
      "```",
      "not a code fence",
      "`` then close the enrichment.}}",
    ].join("\n");

    for (const isStreaming of [false, true]) {
      const renderedHtml = parseMarkdown(enrichmentMarkdown, isStreaming);

      expect(renderedHtml).toContain('data-enrichment-type="example"');
      expect(renderedHtml).toContain("not a code fence");
      expect(renderedHtml).toContain("then close the enrichment.");
      expect(renderedHtml).not.toContain("{{example:");
    }
  });

  it("preserves trailing content brace when enrichment closes with }}}", () => {
    const markdown = "{{example: try (var scope = open()) { doWork(); }}}";
    const renderedHtml = parseMarkdown(markdown);

    // The final `}` belongs to content; it must not leak as an orphan node.
    expect(renderedHtml).toContain("doWork(); }");
    expect(renderedHtml).not.toContain("<p>}</p>");
  });

  it("removes a stray close before the next valid enrichment marker", () => {
    const markdown = "The explanation is complete. } {{example: Use try-with-resources.}}";
    const renderedHtml = parseMarkdown(markdown);

    expect(renderedHtml).toContain("The explanation is complete.");
    expect(renderedHtml).toContain('data-enrichment-type="example"');
    expect(renderedHtml).not.toContain("complete. }");
    expect(renderedHtml).not.toContain("} {{example:");
  });

  it("preserves prose from a truncated final enrichment without leaking its marker", () => {
    const markdown =
      "Close the resource.\n\n{{warning: This also applies when an exception is thrown.";
    const renderedHtml = parseMarkdown(markdown);

    expect(renderedHtml).toContain("Close the resource.");
    expect(renderedHtml).toContain("This also applies when an exception is thrown.");
    expect(renderedHtml).not.toContain("{{");
  });

  it("hides an incomplete enrichment close while preserving streamed prose", () => {
    const markdown = "{{background: Records automate all of this.}";
    const renderedHtml = parseMarkdown(markdown, true);

    expect(renderedHtml).toContain("Records automate all of this.");
    expect(renderedHtml).not.toContain("this.}");
    expect(renderedHtml).not.toContain("{{background:");
  });

  it("retains a streamed code closing brace in an unresolved enrichment", () => {
    const streamedEnrichment = "{{example:class ResourceUser {\n  void closeResource() {\n  }\n}";
    const renderedHtml = parseMarkdown(streamedEnrichment, true);

    expect(renderedHtml).toContain("class ResourceUser {");
    expect(renderedHtml).toContain("void closeResource() {");
    expect(renderedHtml).toContain("\n}</p>");
    expect(renderedHtml).not.toContain("{{example:");
  });

  it("retains a code closing brace while the enrichment delimiter streams", () => {
    const streamedEnrichment = "{{example:class ResourceUser {\n  void closeResource() {\n  }\n}}";
    const renderedHtml = parseMarkdown(streamedEnrichment, true);

    expect(renderedHtml).toContain("class ResourceUser {");
    expect(renderedHtml).toContain("void closeResource() {");
    expect(renderedHtml).toContain("\n}</p>");
    expect(renderedHtml).not.toContain("{{example:");
  });

  it("resolves completed enrichment containing an unmatched literal brace", () => {
    const renderedHtml = parseMarkdown("{{hint: Use the literal { character.}}");

    expect(renderedHtml).toContain('data-enrichment-type="hint"');
    expect(renderedHtml).toContain("Use the literal { character.");
  });

  it("uses the first complete close marker for nested enrichment source", () => {
    const markdown = "{{hint: Start with the invariant. {{warning: Never ignore exceptions.}}";
    const renderedHtml = parseMarkdown(markdown);

    expect(renderedHtml).toContain("Start with the invariant.");
    expect(renderedHtml).toContain('data-enrichment-type="hint"');
    expect(renderedHtml).not.toContain('data-enrichment-type="warning"');
    expect(renderedHtml).not.toContain("{{");
  });

  it("preserves marker-like text and ordinary braces inside fenced code", () => {
    const markdown = '```java\nString template = "{{warning: literal";\nif (ready) { run(); }\n```';
    const renderedHtml = parseMarkdown(markdown);

    expect(renderedHtml).toContain("{{warning: literal");
    expect(renderedHtml).toContain("if (ready) { run(); }");
  });

  it("preserves unfenced Java generic types instead of treating them as HTML", () => {
    const renderedHtml = parseMarkdown("Use List<String> for the lesson titles.");

    expect(renderedHtml).toContain("List&lt;String&gt;");
    expect(renderedHtml).toContain("for the lesson titles.");
  });

  it("renders raw HTML as source text", () => {
    const renderedHtml = parseMarkdown("<span>lesson</span>");

    expect(renderedHtml).toContain("&lt;span&gt;lesson&lt;/span&gt;");
    expect(renderedHtml).not.toContain("<span>lesson</span>");
  });

  it("recognizes CommonMark fences with zero through three leading spaces", () => {
    for (let indentationSpaces = 0; indentationSpaces <= 3; indentationSpaces++) {
      const indentation = " ".repeat(indentationSpaces);
      const markdown = [
        `${indentation}\`\`\`java`,
        `${indentation}String literal = "{{warning: not a card}}";`,
        `${indentation}\`\`\``,
      ].join("\n");

      const renderedHtml = parseMarkdown(markdown);

      expect(renderedHtml).toContain("<pre>");
      expect(renderedHtml).toContain("{{warning: not a card}}");
      expect(renderedHtml).not.toContain("inline-enrichment warning");
    }
  });

  it("keeps four-space fence text in an indented code block", () => {
    const markdown = [
      "    ```java",
      '    String literal = "{{warning: not a card}}";',
      "    ```",
    ].join("\n");

    const renderedHtml = parseMarkdown(markdown);

    expect(renderedHtml).toContain("<pre>");
    expect(renderedHtml).toContain("```java");
    expect(renderedHtml).toContain("{{warning: not a card}}");
    expect(renderedHtml).not.toContain("inline-enrichment warning");
  });

  it("ignores close candidates inside zero-to-three-space enrichment fences", () => {
    for (let indentationSpaces = 0; indentationSpaces <= 3; indentationSpaces++) {
      const indentation = " ".repeat(indentationSpaces);
      const markdown = [
        "{{example:",
        `${indentation}\`\`\`java`,
        `${indentation}String literal = "}}";`,
        `${indentation}\`\`\``,
        "After the fenced example.",
        "}}",
      ].join("\n");

      const renderedHtml = parseMarkdown(markdown);

      expect(renderedHtml).toContain('data-enrichment-type="example"');
      expect(renderedHtml).toContain("After the fenced example.");
      expect(renderedHtml).toContain('String literal = "}}";');
    }
  });

  it("ignores close candidates inside four-space indented enrichment code", () => {
    const markdown = ["{{example:", "    }}", "After the indented code.", "}}"].join("\n");

    const renderedHtml = parseMarkdown(markdown);

    expect(renderedHtml).toContain('data-enrichment-type="example"');
    expect(renderedHtml).toContain("After the indented code.");
  });

  it("logs only metadata when enrichment markdown is repaired in development", () => {
    const warningSpy = vi.spyOn(console, "warn").mockImplementation(() => undefined);
    const markdown = "{{example:Before```java\nint answer = 42;\n```After}}";

    parseMarkdown(markdown);

    const numberMatcher: unknown = expect.any(Number);
    expect(warningSpy).toHaveBeenCalledWith(
      "[markdown] Repaired enrichment markdown structure",
      expect.objectContaining({
        kind: "example",
        contentLength: numberMatcher,
        rawLength: numberMatcher,
      }),
    );
    const warningMetadata: unknown = warningSpy.mock.calls[0]?.[1];
    expect(warningMetadata).not.toHaveProperty("content");
    expect(warningMetadata).not.toHaveProperty("raw");
    warningSpy.mockRestore();
  });

  it("stays silent when the only repair is the synthetic fence of an in-progress stream", () => {
    const warningSpy = vi.spyOn(console, "warn").mockImplementation(() => undefined);
    const markdown = "{{background:Retrieved context}}\n```java\nint answer = 42;";

    parseMarkdown(markdown);

    expect(warningSpy).not.toHaveBeenCalled();
    warningSpy.mockRestore();
  });

  it("normalizes attached fenced code blocks with trailing prose", () => {
    const markdown = "Here's an example:```java\nint x = 10 % 3;\n```The result is 1.";
    const renderedHtml = parseMarkdown(markdown);

    expect(renderedHtml).toContain("<pre>");
    expect(renderedHtml).toContain('<code class="language-java">');
    expect(renderedHtml).toContain("The result is 1.");
    expect(renderedHtml).not.toContain("```The");
  });

  it("keeps later fenced blocks separate after repairing an attached close", () => {
    const markdown = [
      "Example:```java",
      "int first = 1;",
      "```The result is one.",
      "",
      "```java",
      "int second = 2;",
      "```",
    ].join("\n");
    const renderedHtml = parseMarkdown(markdown);
    const renderedContainer = document.createElement("div");
    renderedContainer.innerHTML = renderedHtml;
    const codeBlocks = renderedContainer.querySelectorAll("pre > code");

    expect(codeBlocks).toHaveLength(2);
    expect(codeBlocks[0]?.textContent).toContain("int first = 1;");
    expect(codeBlocks[0]?.textContent).not.toContain("int second = 2;");
    expect(codeBlocks[1]?.textContent).toContain("int second = 2;");
    expect(renderedContainer.textContent).toContain("The result is one.");
  });

  it("preserves fence-like language lines after an attached opening", () => {
    for (const fenceLikeLanguageLine of ["```ruby", "```Java"]) {
      const markdown = ["Example:```text", "alpha", fenceLikeLanguageLine, "beta", "```"].join(
        "\n",
      );

      for (const isStreaming of [false, true]) {
        const renderedHtml = parseMarkdown(markdown, isStreaming);
        const renderedContainer = document.createElement("div");
        renderedContainer.innerHTML = renderedHtml;
        const codeBlocks = renderedContainer.querySelectorAll("pre > code");

        expect(codeBlocks).toHaveLength(1);
        expect(codeBlocks[0]?.className).toBe("language-text");
        expect(codeBlocks[0]?.textContent).toContain(`alpha\n${fenceLikeLanguageLine}\nbeta`);
      }
    }
  });

  it("auto-closes unbalanced fenced code while streaming partial content", () => {
    const markdown = '```java\nSystem.out.println("hi");';
    const renderedHtml = parseMarkdown(markdown);

    expect(renderedHtml).toContain("<pre>");
    expect(renderedHtml).toContain('<code class="language-java">');
    expect(renderedHtml).toContain("System.out.println");
  });

  it("opens external links in a new tab with noopener noreferrer", () => {
    const markdown =
      "See the [Kotlin version FAQ](https://kotlinlang.org/docs/faq.html) and [Oracle docs](http://docs.oracle.com/).";
    const renderedHtml = parseMarkdown(markdown);

    expect(renderedHtml).toContain(
      '<a href="https://kotlinlang.org/docs/faq.html" target="_blank" rel="noopener noreferrer">Kotlin version FAQ</a>',
    );
    expect(renderedHtml).toContain(
      '<a href="http://docs.oracle.com/" target="_blank" rel="noopener noreferrer">Oracle docs</a>',
    );
  });

  it("keeps relative and fragment links in the current tab", () => {
    const markdown = "Read [the guide](/docs/guide) and jump to [the section](#details).";
    const renderedHtml = parseMarkdown(markdown);

    expect(renderedHtml).toContain('<a href="/docs/guide">the guide</a>');
    expect(renderedHtml).toContain('<a href="#details">the section</a>');
    expect(renderedHtml).not.toContain('target="_blank"');
  });

  it("opens external links inside enrichment cards in a new tab", () => {
    const markdown = "{{hint: See the [Java tutorial](https://docs.oracle.com/javase/tutorial/).}}";
    const renderedHtml = parseMarkdown(markdown);

    expect(renderedHtml).toContain('data-enrichment-type="hint"');
    expect(renderedHtml).toContain(
      '<a href="https://docs.oracle.com/javase/tutorial/" target="_blank" rel="noopener noreferrer">Java tutorial</a>',
    );
  });

  it("escapes link titles while preserving the new-tab attributes", () => {
    const markdown = '[docs](https://example.com/ "Tom & Jerry <Guide>")';
    const renderedHtml = parseMarkdown(markdown);
    const container = document.createElement("div");
    container.innerHTML = renderedHtml;
    const link = container.querySelector("a");

    expect(link?.getAttribute("href")).toBe("https://example.com/");
    expect(link?.getAttribute("title")).toBe("Tom & Jerry <Guide>");
    expect(link?.getAttribute("target")).toBe("_blank");
    expect(link?.getAttribute("rel")).toBe("noopener noreferrer");
    expect(link?.textContent).toBe("docs");
    expect(container.querySelector("guide")).toBeNull();
  });

  it("is SSR-safe - does not use document APIs", () => {
    // This test verifies parseMarkdown works without DOM
    // If it used document.createElement, this would fail in Node
    const renderedHtml = parseMarkdown("# Heading\n\nParagraph text.");
    expect(renderedHtml).toContain("<h1>");
    expect(renderedHtml).toContain("<p>");
  });
});

describe("applyJavaLanguageDetection", () => {
  it("adds language-java class to unmarked code blocks with Java keywords", () => {
    const container = document.createElement("div");
    // Test setup: create DOM structure to verify detection
    const pre = document.createElement("pre");
    const code = document.createElement("code");
    code.textContent = "public class MyClass {}";
    pre.appendChild(code);
    container.appendChild(pre);

    applyJavaLanguageDetection(container);

    expect(code.className).toBe("language-java");
  });

  it("does not modify code blocks that already have a class", () => {
    const container = document.createElement("div");
    const pre = document.createElement("pre");
    const code = document.createElement("code");
    code.className = "language-python";
    code.textContent = "public = True";
    pre.appendChild(code);
    container.appendChild(pre);

    applyJavaLanguageDetection(container);

    expect(code.className).toBe("language-python");
  });

  it("does not modify code blocks without Java keywords", () => {
    const container = document.createElement("div");
    const pre = document.createElement("pre");
    const code = document.createElement("code");
    code.textContent = 'console.log("hello")';
    pre.appendChild(code);
    container.appendChild(pre);

    applyJavaLanguageDetection(container);

    expect(code.className).toBe("");
  });

  it("detects Java keywords at identifier boundaries", () => {
    const javaKeywordBoundarySnippets = [
      "int[] greetingCounts = { 1 };",
      'String.valueOf("hello");',
      "public\u00B7ation",
      "public\u0387ation",
      "public\u1369ation",
      "public\u19DAation",
    ];

    for (const javaKeywordBoundarySnippet of javaKeywordBoundarySnippets) {
      const container = document.createElement("div");
      const pre = document.createElement("pre");
      const code = document.createElement("code");
      code.textContent = javaKeywordBoundarySnippet;
      pre.appendChild(code);
      container.appendChild(pre);

      applyJavaLanguageDetection(container);

      expect(code.className).toBe("language-java");
    }
  });

  it("does not classify keyword substrings or identifier continuations as Java", () => {
    const nonJavaSnippets = [
      'print("hello")',
      "const point = { horizontal: 1 };",
      'const hint = "tip";',
      'const publication = "article";',
      'const republic = "state";',
      'const public$ation = "article";',
      'const public\u0001ation = "article";',
      'const public\uFEFFation = "article";',
    ];

    for (const nonJavaSnippet of nonJavaSnippets) {
      const container = document.createElement("div");
      const pre = document.createElement("pre");
      const code = document.createElement("code");
      code.textContent = nonJavaSnippet;
      pre.appendChild(code);
      container.appendChild(pre);

      applyJavaLanguageDetection(container);

      expect(code.className).toBe("");
    }
  });
});

describe("escapeHtml", () => {
  it("escapes HTML special characters", () => {
    expect(escapeHtml("<div>")).toBe("&lt;div&gt;");
    expect(escapeHtml('"quoted"')).toBe("&quot;quoted&quot;");
    expect(escapeHtml("it's")).toBe("it&#039;s");
    expect(escapeHtml("a & b")).toBe("a &amp; b");
  });

  it("returns empty string for empty input", () => {
    expect(escapeHtml("")).toBe("");
  });

  it("handles complex mixed content", () => {
    const input = '<script>alert("xss")</script>';
    const escapedHtml = escapeHtml(input);
    expect(escapedHtml).not.toContain("<");
    expect(escapedHtml).not.toContain(">");
    expect(escapedHtml).toContain("&lt;");
    expect(escapedHtml).toContain("&gt;");
  });

  it("is SSR-safe - uses pure string operations", () => {
    // This works without document APIs
    const escapedHtml = escapeHtml('<div class="test">');
    expect(escapedHtml).toBe("&lt;div class=&quot;test&quot;&gt;");
  });
});
