const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');

const source = fs.readFileSync(path.join(__dirname, '../../main/resources/web/app.js'), 'utf8');
const start = source.indexOf('function friendlyCapability(');
const end = source.indexOf('\nfunction proxyReportsFor(', start);
assert.ok(start >= 0 && end > start, 'production capability labels exist');

test('the HTTP capability badge describes configuration support on a plugin messaging node', () => {
  const context = vm.createContext({
    node: {acceptedCapabilities: ['config.proxy-method.v2'], proxyMethod: 'PLUGINMESSAGING'}
  });
  vm.runInContext(source.slice(start, end), context);
  const badges = vm.runInContext('managedCapabilities(node)', context);
  assert.deepEqual(Array.from(badges), ['HTTP proxy method configuration supported']);
});
