// Minimal stub: upstream without local extensions returns false here.
pub fn is_studio_manual_approval(approval_id: &str, session_id: Option<&str>) -> bool {
  let _ = (approval_id, session_id);
  false
}
