// ES module entry for r1-model.js. The model itself lives only in r1-model.js (a classic script that
// also works as CommonJS); importing it here runs it, it sets self.R1Model, and this re-exports that.
import './r1-model.js';

const R1Model = self.R1Model;
export default R1Model;
export const { create, lights, environment, DIM, LOOK, FINISH } = R1Model;
