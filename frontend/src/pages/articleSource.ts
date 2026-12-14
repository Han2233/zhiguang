import type { Element, Root } from "hast";

const blockTags = new Set(["p", "h1", "h2", "h3", "h4", "h5", "h6", "li", "pre", "tr", "table", "blockquote"]);

export function markSourceLines() {
  function visit(node: Root | Element) {
    if (node.type === "element" && blockTags.has(node.tagName) && node.position) {
      node.properties.dataSourceStart = node.position.start.line;
      node.properties.dataSourceEnd = node.position.end.line;
    }
    for (const child of node.children) if (child.type === "element") visit(child);
  }
  return (tree: Root) => visit(tree);
}

type SourceBlock = { start: number; end: number };

// DOM 顺序中父节点在前。每行选最窄的块，同宽时优先更深的子节点。
export function sourceBlockIndices(blocks: SourceBlock[], start: number, end: number): number[] {
  const sorted = blocks.map((block, index) => ({ ...block, index }))
    .filter(block => block.start <= end && start <= block.end)
    .sort((a, b) => (a.end - a.start) - (b.end - b.start) || b.index - a.index);
  const indices = new Set<number>();
  for (let line = start; line <= end; line++) {
    const match = sorted.find(block => block.start <= line && line <= block.end);
    if (match) indices.add(match.index);
  }
  return [...indices];
}

export function sourceTargets(root: HTMLElement | null, start: number, end: number): HTMLElement[] {
  if (!root) return [];
  const nodes = Array.from(root.querySelectorAll<HTMLElement>("[data-source-start][data-source-end]"));
  const ranges = nodes.map(node => ({ start: Number(node.dataset.sourceStart), end: Number(node.dataset.sourceEnd) }));
  return sourceBlockIndices(ranges, start, end).map(i => nodes[i]);
}
