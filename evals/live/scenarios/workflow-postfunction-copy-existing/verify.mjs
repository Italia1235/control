import { verifyCopy } from '../../postfunction-copy-common.mjs';

// GH-37: copy_existing of the ScriptRunner function of Reopen to three transitions. Contract: the exported descriptor and the tool trace
// (read of the source, one plan with copy_existing addressed by position and fingerprint, one apply, no script text in answers, nothing foreign).
// Advisory: presentation of the preview only.
export default verifyCopy;
