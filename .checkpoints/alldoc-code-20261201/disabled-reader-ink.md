# AllDoc source checkpoint: disabled reader controls

Appearance, View, Share, and Export explicitly use the shared neutral disabled-content recipe through AllDoc's UI namespace. Enabled colors, custom raw bindings, geometry and native input state remain unchanged.

The app now records local UI overlay 18bfc507c8553d174b85c5eba94f9766ed03a0e7, based on published upstream 9f483242bec3ff016c290db4179ab48a856d3ed4. The reviewed library change and two regression tests remain local to the dependency repository; this checkpoint does not publish that repository or its bundle.

Independent source review passed. Compilation, current-artifact pixel tests and physical acceptance are pending. This is a source checkpoint, not a production release or a self-contained release checkout.

The prior checkpoint's exclusions remain: four protected user files, generated notice assets, dependency bundles, binary fixtures, APKs, evidence and credentials. Their local files are preserved. Earlier historical test results do not qualify this source revision.
