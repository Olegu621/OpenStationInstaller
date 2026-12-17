#!/system/bin/sh
set -u
base=$(mktemp -d /data/local/tmp/os-audio-test.XXXXXX) || exit 1
cd "$base" || exit 1
clean() {
  rm -f src good.xml good.xml.tmp dangling.tmp parent.tmp missing.tmp
  cd / && rmdir "$base"
}
trap clean EXIT
echo "sdk=$(getprop ro.build.version.sdk)"
printf ok > src
printf old > good.xml
test -f good.xml || exit 1
cp -f src good.xml.tmp; echo "regular=$?"
ln -s nowhere dangling.tmp
cp -f src dangling.tmp; echo "missing_leaf=$?"
ln -s missing-dir/x parent.tmp
cp -f src parent.tmp; echo "missing_parent=$?"
cp -f src missing-dir/missing.tmp; echo "absent_directory=$?"
cp -f no-source missing.tmp; echo "absent_source=$?"
rm -f nowhere
