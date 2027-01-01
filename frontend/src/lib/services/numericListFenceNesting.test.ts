import { Marked } from "marked";
import { describe, expect, it, vi } from "vitest";
import { nestNumericListFences } from "./numericListFenceNesting";
import { parseMarkdown } from "./markdown";

function renderMarkdown(markdown: string, isStreaming: boolean): HTMLDivElement {
  const renderedContainer = document.createElement("div");
  renderedContainer.innerHTML = parseMarkdown(markdown, isStreaming);
  return renderedContainer;
}

describe("numeric list fence nesting", () => {
  it("keeps fenced template code inside numeric list items", () => {
    for (const numericListMarker of ["1.", "12.", "100.", "123456789."]) {
      const requiredIndentation = " ".repeat(numericListMarker.length + 1);
      for (const sourceIndentation of ["", requiredIndentation]) {
        const markdown = [
          `${numericListMarker} Template example`,
          `${sourceIndentation}\`\`\`text`,
          `${sourceIndentation}{{name}}`,
          `${sourceIndentation}Goodbye`,
          `${sourceIndentation}\`\`\``,
        ].join("\n");

        for (const isStreaming of [false, true]) {
          const renderedContainer = renderMarkdown(markdown, isStreaming);
          const nestedCodeBlocks = renderedContainer.querySelectorAll("ol > li pre > code");

          expect(nestedCodeBlocks).toHaveLength(1);
          expect(nestedCodeBlocks[0]?.textContent).toContain("{{name}}\nGoodbye");
          expect(renderedContainer.querySelectorAll(":scope > pre")).toHaveLength(0);
        }
      }
    }
  });

  it("keeps fence-like lines literal inside nested template code", () => {
    const markdownLines = [
      "1. Template example",
      "```text",
      "{{name}}",
      "```ruby",
      "Goodbye",
      "```",
    ];

    for (const lineSeparator of ["\n", "\r\n", "\r"]) {
      const markdown = markdownLines.join(lineSeparator);
      for (const isStreaming of [false, true]) {
        const renderedContainer = renderMarkdown(markdown, isStreaming);
        const nestedCodeBlocks = renderedContainer.querySelectorAll("ol > li pre > code");

        expect(nestedCodeBlocks).toHaveLength(1);
        expect(nestedCodeBlocks[0]?.textContent).toContain("{{name}}\n```ruby\nGoodbye");
        expect(renderedContainer.querySelectorAll(":scope > pre")).toHaveLength(0);
      }
    }
  });

  it("does not reparent fences after numeral-looking paragraph text", () => {
    const markdown = [
      "Before explanation.",
      "123456789. This remains paragraph text.",
      "```java",
      "int answer = 1;",
      "```",
    ].join("\n");

    for (const isStreaming of [false, true]) {
      const renderedContainer = renderMarkdown(markdown, isStreaming);

      expect(renderedContainer.querySelectorAll("ol")).toHaveLength(0);
      expect(renderedContainer.querySelector("p")?.textContent).toContain(
        "123456789. This remains paragraph text.",
      );
      expect(renderedContainer.querySelectorAll(":scope > pre > code")).toHaveLength(1);
    }
  });

  it("keeps mixed-indentation backtick and tilde fences in one nested block", () => {
    for (const fenceMarker of ["```", "~~~"]) {
      for (const sourceIndentation of [
        { opening: "  ", closing: "     " },
        { opening: "      ", closing: "   " },
      ]) {
        const markdown = [
          "1. Template example",
          `${sourceIndentation.opening}${fenceMarker}text`,
          `${sourceIndentation.opening}{{name}}`,
          `${sourceIndentation.closing}${fenceMarker}`,
        ].join("\n");

        for (const isStreaming of [false, true]) {
          const renderedContainer = renderMarkdown(markdown, isStreaming);

          expect(renderedContainer.querySelectorAll("ol > li pre > code")).toHaveLength(1);
          expect(renderedContainer.querySelectorAll(":scope > pre")).toHaveLength(0);
        }
      }
    }
  });

  it("accepts CommonMark closing indentation after a column-zero opening fence", () => {
    for (const fenceMarker of ["```", "~~~"]) {
      for (const closingOffset of [1, 2, 3, 4]) {
        const closingIndentation = " ".repeat(3 + closingOffset);
        const markdown = [
          "1. Template example",
          `${fenceMarker}text`,
          "template body",
          `${closingIndentation}${fenceMarker}`,
        ].join("\n");

        for (const isStreaming of [false, true]) {
          const renderedContainer = renderMarkdown(markdown, isStreaming);
          const nestedCodeBlocks = renderedContainer.querySelectorAll("ol > li pre > code");

          expect(nestedCodeBlocks).toHaveLength(1);
          expect(nestedCodeBlocks[0]?.textContent).toContain("template body");
          expect(nestedCodeBlocks[0]?.textContent?.includes(fenceMarker)).toBe(closingOffset === 4);
        }
      }
    }
  });

  it("repairs fences in consecutive list items and after headings", () => {
    const consecutiveItems = [
      "1. First",
      "```text",
      "first",
      "```",
      "2. Second",
      "```text",
      "second",
      "```",
    ].join("\n");
    const afterHeading = [
      "# Template heading",
      "14. Template example",
      "```text",
      "{{name}}",
      "```",
    ].join("\n");

    for (const isStreaming of [false, true]) {
      const consecutiveContainer = renderMarkdown(consecutiveItems, isStreaming);
      const headingContainer = renderMarkdown(afterHeading, isStreaming);

      expect(consecutiveContainer.querySelectorAll("ol > li pre > code")).toHaveLength(2);
      expect(consecutiveContainer.querySelectorAll(":scope > pre")).toHaveLength(0);
      expect(headingContainer.querySelector("h1")?.textContent).toBe("Template heading");
      expect(headingContainer.querySelectorAll("ol > li pre > code")).toHaveLength(1);
    }
  });

  it("keeps fenced code inside ordered lists nested under unordered items", () => {
    const markdown = [
      "- Outer item",
      "  1. Nested template",
      "  ```text",
      "  {{name}}",
      "  ```",
    ].join("\n");

    for (const isStreaming of [false, true]) {
      const renderedContainer = renderMarkdown(markdown, isStreaming);

      expect(renderedContainer.querySelectorAll("ul > li > ol > li pre > code")).toHaveLength(1);
      expect(renderedContainer.querySelectorAll("ul > li > pre")).toHaveLength(0);
    }
  });

  it("uses one structural lex pass for many ordered list markers", () => {
    const markdown = Array.from(
      { length: 200 },
      (_, listNumber) => `${listNumber + 1}. Template ${listNumber}\n\`\`\`text\n{{name}}\n\`\`\``,
    ).join("\n");
    const structuralMarkdownParser = new Marked({ gfm: true, breaks: true });
    const structuralLexSpy = vi.spyOn(structuralMarkdownParser, "lexer");

    const nestedMarkdown = nestNumericListFences(markdown, structuralMarkdownParser);

    expect(nestedMarkdown).toContain("1. Template 0\n   ```text\n   {{name}}\n   ```");
    expect(nestedMarkdown).toContain("200. Template 199\n     ```text\n     {{name}}\n     ```");
    expect(structuralLexSpy).toHaveBeenCalledOnce();
  });

  it("lifts a flush-left code body under continuation-indented rails into the list item", () => {
    for (const fenceMarker of ["```", "~~~"]) {
      for (const lineSeparator of ["\n", "\r\n", "\r"]) {
        const markdown = [
          "1. Step one",
          `   ${fenceMarker}java`,
          "int x = 1;",
          "int y = 2;",
          `   ${fenceMarker}`,
          "2. Step two",
        ].join(lineSeparator);

        for (const isStreaming of [false, true]) {
          const renderedContainer = renderMarkdown(markdown, isStreaming);
          const nestedCodeBlocks = renderedContainer.querySelectorAll("ol > li pre > code");

          expect(nestedCodeBlocks).toHaveLength(1);
          expect(nestedCodeBlocks[0].textContent).toContain("int x = 1;\nint y = 2;");
          expect(renderedContainer.querySelectorAll("ol > li")).toHaveLength(2);
          expect(renderedContainer.querySelectorAll("ol > li")[1].textContent).toContain(
            "Step two",
          );
          expect(renderedContainer.querySelectorAll(":scope > pre")).toHaveLength(0);
        }
      }
    }
  });

  it("lifts a mixed-indentation method body under continuation-indented rails into the list item", () => {
    for (const fenceMarker of ["```", "~~~"]) {
      for (const isStreaming of [false, true]) {
        const markdown = [
          "1. Define a method that prints a greeting.",
          `   ${fenceMarker}java`,
          "public void greet() {",
          '    System.out.println("Hello");',
          "}",
          `   ${fenceMarker}`,
          "2. Call the method from main.",
        ].join("\n");

        const renderedContainer = renderMarkdown(markdown, isStreaming);
        const nestedCodeBlocks = renderedContainer.querySelectorAll("ol > li pre > code");

        expect(nestedCodeBlocks).toHaveLength(1);
        expect(nestedCodeBlocks[0].textContent).toContain("public void greet() {");
        expect(nestedCodeBlocks[0].textContent).toContain('System.out.println("Hello");');
        expect(nestedCodeBlocks[0].textContent).toContain("\n}\n");
        expect(renderedContainer.querySelectorAll("ol > li")).toHaveLength(2);
        expect(renderedContainer.querySelectorAll(":scope > pre")).toHaveLength(0);
      }
    }
  });

  it("rescues an identical flush-left body regardless of the opening fence's column", () => {
    for (const fenceMarker of ["```", "~~~"]) {
      for (const openingIndentation of ["", "   "]) {
        for (const closingOffset of [0, 1, 2, 3]) {
          const closingIndentation = " ".repeat(3 + closingOffset);
          const markdown = [
            "1. Template example",
            `${openingIndentation}${fenceMarker}text`,
            "template body",
            `${closingIndentation}${fenceMarker}`,
          ].join("\n");

          for (const isStreaming of [false, true]) {
            const renderedContainer = renderMarkdown(markdown, isStreaming);
            const nestedCodeBlocks = renderedContainer.querySelectorAll("ol > li pre > code");

            expect(nestedCodeBlocks).toHaveLength(1);
            expect(nestedCodeBlocks[0].textContent).toContain("template body");
            expect(renderedContainer.querySelectorAll(":scope > pre")).toHaveLength(0);
          }
        }
      }
    }
  });

  it("preserves over-indented body content under a flush-left opening fence", () => {
    for (const fenceMarker of ["```", "~~~"]) {
      for (const isStreaming of [false, true]) {
        const markdown = ["1. Step", `${fenceMarker}java`, "     int x = 1;", fenceMarker].join(
          "\n",
        );

        const renderedContainer = renderMarkdown(markdown, isStreaming);
        const nestedCodeBlocks = renderedContainer.querySelectorAll("ol > li pre > code");

        expect(nestedCodeBlocks).toHaveLength(1);
        expect(nestedCodeBlocks[0].textContent?.startsWith("     ")).toBe(true);
        expect(nestedCodeBlocks[0].textContent).toContain("     int x = 1;");
        expect(renderedContainer.querySelectorAll(":scope > pre")).toHaveLength(0);
      }
    }
  });
});
