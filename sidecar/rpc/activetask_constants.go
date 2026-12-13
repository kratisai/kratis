package rpc

// Wire values of the ACTIVE_TASK patch contract shared with the control-plane
// renderer (service/ActiveTaskPrompt.java). Parity tests in both codebases fail
// the build when either copy drifts, so edit both sides together.
const (
	activeTaskTaskMarkerPrefix    = "<!-- kratis:task:"
	activeTaskGuidanceHeading     = "## Guidance updates (newest last)"
	activeTaskSkillsStartMarker   = "<!-- kratis:skills:start -->"
	activeTaskSkillsEndMarker     = "<!-- kratis:skills:end -->"
	activeTaskSkillsHeading       = "## Available Skills"
	activeTaskAgentScratchHeading = "## Agent scratch (agent owns below this line)"
	guidanceSentinelPrefix        = "kratis-guidance:"
	noneYetPlaceholder            = "_None yet_"
	activeTaskGuidanceDir         = ".kratis/active-task/guidance/"
	activeTaskInlinePromptLimit   = 512
	activeTaskHeadChars           = 200
)
