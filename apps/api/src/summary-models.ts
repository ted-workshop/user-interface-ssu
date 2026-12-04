export const AGENTIC_VIDEO_MODELS = [
  "gemini-3.5-flash-lite",
  "gemini-3.6-flash",
  "gemini-3.7-flash",
] as const;

const supportedModels = new Set<string>(AGENTIC_VIDEO_MODELS);

export function isSupportedAgenticVideoModel(model: string) {
  return supportedModels.has(model);
}
