export function conversationHistory(turns: readonly {
  question: string;
  explanation?: string;
  claims?: readonly { text: string }[];
  insufficient?: string | boolean;
}[]) {
  // Supply the opening and most recent turns. The server decides which ones to use.
  const recent = turns.length > 32 ? [turns[0], ...turns.slice(-31)] : turns;
  const answers = recent.map(turn => {
    if (turn.insufficient) return "";
    const answer = [turn.explanation, ...(turn.claims?.map(claim => claim.text) ?? [])]
      .filter(text => text?.trim()).join("\n").trim();
    const prefix = answer.slice(0, 1050);
    return /[\uD800-\uDBFF]$/.test(prefix) ? prefix.slice(0, -1) : prefix;
  });
  return {
    questions: recent.map(turn => turn.question),
    ...(answers.some(Boolean) ? { previousAnswers: answers } : {})
  };
}
