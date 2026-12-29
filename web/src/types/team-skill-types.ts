export interface TeamSkillDto {
  createdAt: string
  description: string
  enabled: boolean
  id: string
  name: string
  scope: TeamSkillScope
  updatedAt: string
}

export type TeamSkillScope = 'AGENT' | 'PLANNING'

export interface UpdateTeamSkillRequest {
  enabled?: boolean
  scope?: TeamSkillScope
}
