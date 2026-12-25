// The battery of patch 0125 as Android sees it. One child process per boot: the driver's variables are set once.
#include <sys/wait.h>
#include <unistd.h>
#include "kshim.h"
#include "battery_kern.c"
#include "text.inc"

static int bad, checks;
#define EQ(a, b) do { long long x_ = (long long)(a), y_ = (long long)(b); checks++; \
	if (x_ != y_) { bad++; printf("FAIL %s:%d: %s = %lld, not %lld\n", __FILE__, __LINE__, #a, x_, y_); } } while (0)
#define STR(a, b) do { const char *x_ = (a); checks++; \
	if (strcmp(x_, b)) { bad++; printf("FAIL %s:%d: %s = \"%s\", not \"%s\"\n", __FILE__, __LINE__, #a, x_, b); } } while (0)

char klog[1024];
unsigned long jiffies = (unsigned long)-300 * HZ;	// as after a real boot: it wraps in the first minutes
static struct power_supply *psys[4];
static int npsy, nplat, nfile, fail_at, step;

static bool fails(void) { return ++step == fail_at; }
struct platform_device *platform_device_alloc(const char *name, int id)
{
	struct platform_device *p;

	EQ(id, PLATFORM_DEVID_NONE);
	STR(name, "9020000.goldfish_battery");
	if (fails())
		return NULL;
	p = calloc(1, sizeof(*p));
	nplat++;
	return p;
}
int platform_device_add(struct platform_device *p) { (void)p; return fails() ? -EEXIST : 0; }
void platform_device_put(struct platform_device *p) { nplat--; free(p); }
void platform_device_unregister(struct platform_device *p) { platform_device_put(p); }
int device_add_groups(struct device *d, const struct attribute_group **g)
{
	(void)d;
	STR(g[0]->attrs[0]->name, "vmbatt");
	if (fails())
		return -ENOMEM;
	return nfile++, 0;
}
struct power_supply *power_supply_register(struct device *d, const struct power_supply_desc *desc, const struct power_supply_config *c)
{
	struct power_supply *p;

	(void)d;
	EQ(c->no_wakeup_source, 1);
	EQ(desc->no_thermal, 1);
	if (fails())
		return ERR_PTR(-ENOMEM);
	p = calloc(1, sizeof(*p));
	p->desc = desc;
	return psys[npsy++] = p;
}
void power_supply_unregister(struct power_supply *p)
{
	for (int i = 0; i < npsy; i++)
		if (psys[i] == p)
			psys[i] = psys[--npsy];
	free(p);
}
void power_supply_changed(struct power_supply *p) { p->events++; }

static void pass(unsigned long j)	// time goes by, the work runs when it is due
{
	for (; j; j--) {
		if (batt_work.pending && !time_before(jiffies, batt_work.at)) {
			batt_work.pending = false;
			batt_work.work.fn(&batt_work.work);
		}
		jiffies++;
	}
}

static struct power_supply *find(const char *name)
{
	for (int i = 0; i < npsy; i++)
		if (!strcmp(psys[i]->desc->name, name))
			return psys[i];
	return NULL;
}
static int get(const char *name, enum power_supply_property p)
{
	struct power_supply *psy = find(name);
	union power_supply_propval v = { .intval = -999 };

	for (size_t i = 0; i < psy->desc->num_properties; i++)
		if (psy->desc->properties[i] == p) {
			EQ(psy->desc->get_property(psy, p, &v), 0);
			return v.intval;
		}
	return -999;
}
static ssize_t put(const char *line) { return dev_attr_vmbatt.store(NULL, &dev_attr_vmbatt, line, strlen(line)); }
static const char *line(void)
{
	static char b[4096];

	EQ(dev_attr_vmbatt.show(NULL, &dev_attr_vmbatt, b), strlen(b));
	return b;
}

// BatteryService of Android 10 to 17: when it turns the device off
static bool shuts_down(int present, int level, const char *status, int temp)
{
	return (level <= 0 && present && strcmp(status, "Charging")) || temp > 680;
}
// The health service reads the files one by one, so old and new values can come together: a level of one line, a status
// of another. None of the values alone may be dangerous, whatever the others are.
static void safe(const char *from)
{
	int level = get("battery", POWER_SUPPLY_PROP_CAPACITY), temp = get("battery", POWER_SUPPLY_PROP_TEMP);
	int st = get("battery", POWER_SUPPLY_PROP_STATUS), present = get("battery", POWER_SUPPLY_PROP_PRESENT), before = bad;

	EQ(level >= 2 && level <= 100, 1);
	EQ(temp >= -200 && temp <= 600, 1);
	EQ(shuts_down(1, level, "Discharging", temp), 0);
	// "Unknown" counts as plugged in; only a battery that is not there may say it
	EQ(st == POWER_SUPPLY_STATUS_UNKNOWN, !present);
	EQ(get("battery", POWER_SUPPLY_PROP_CAPACITY_LEVEL), -999);
	EQ(get("battery", POWER_SUPPLY_PROP_VOLTAGE_NOW) >= 2500000, 1);
	EQ(get("battery", POWER_SUPPLY_PROP_CHARGE_COUNTER) > 0, 1);
	if (bad != before)
		printf("  after \"%s\"\n", from);
}

static int start(const char *cmdline)
{
	char *s;
	int r;

	if (cmdline) {
		s = strdup(cmdline);
		EQ(early(s), 1);
		STR(s, cmdline);
		free(s);
	}
	r = boot();
	if (npsy)
		safe(cmdline);
	return r;
}

static void none(void) { EQ(start(NULL), 0); EQ(npsy, 0); EQ(nplat, 0); EQ(nfile, 0); STR(klog, ""); }
static void zero(void) { EQ(start("0"), 0); EQ(npsy, 0); EQ(nplat, 0); }
static void off(void) { EQ(start("off"), 0); EQ(npsy, 0); EQ(nplat, 0); }
static void full(void)
{
	EQ(start("1"), 0);
	EQ(npsy, 2);
	EQ(nfile, 1);
	STR(line(), "100,2,1,250,4200,5000000\n");
	STR(klog, "vmbatt: battery at 100%, plugged in\n");
	pass(100 * HZ);
	EQ(find("battery")->events + find("charger")->events, 0);
}
static void garbage(void)
{
	EQ(start("50%"), 0);
	EQ(npsy, 2);
	STR(line(), "100,2,1,250,4200,5000000\n");
}
static void garbage_warns(void)
{
	char s[] = "57,2,1";	// too few

	EQ(early(s), 1);
	EQ(!!strstr(klog, "cannot read \"57,2,1\""), 1);
	EQ(boot(), 0);
	STR(line(), "100,2,1,250,4200,5000000\n");
}
// what BatteryMonitor looks for, in the words it knows
static void words(void)
{
	EQ(start("57,3,0,301,3912,2650000"), 0);
	STR(POWER_SUPPLY_TYPE_TEXT[find("battery")->desc->type], "Battery");
	STR(POWER_SUPPLY_TYPE_TEXT[find("charger")->desc->type], "Mains");
	STR(POWER_SUPPLY_STATUS_TEXT[get("battery", POWER_SUPPLY_PROP_STATUS)], "Discharging");
	STR(POWER_SUPPLY_HEALTH_TEXT[get("battery", POWER_SUPPLY_PROP_HEALTH)], "Good");
	STR(POWER_SUPPLY_TECHNOLOGY_TEXT[get("battery", POWER_SUPPLY_PROP_TECHNOLOGY)], "Li-ion");
	EQ(get("battery", POWER_SUPPLY_PROP_PRESENT), 1);
	EQ(get("battery", POWER_SUPPLY_PROP_CAPACITY), 57);
	EQ(get("battery", POWER_SUPPLY_PROP_TEMP), 301);
	EQ(get("battery", POWER_SUPPLY_PROP_VOLTAGE_NOW), 3912000);
	EQ(get("battery", POWER_SUPPLY_PROP_CHARGE_COUNTER), 2650000);
	EQ(get("charger", POWER_SUPPLY_PROP_ONLINE), 0);
	static const struct { const char *in, *out, *status, *type; int online; } T[] = {
		{"80,2,1,300", "80,2,1,300,4080,4000000\n", "Charging", "Mains", 1},
		{"80,4,2,300", "80,4,2,300,4080,4000000\n", "Not charging", "USB", 1},
		{"100,5,4,300", "100,5,4,300,4200,5000000\n", "Full", "Wireless", 1},
		{"100,5,8,300", "100,5,1,300,4200,5000000\n", "Full", "Mains", 1},	// a dock
		{"80,1,2,300", "80,2,2,300,4080,4000000\n", "Charging", "USB", 1},	// unknown
		{"80,1,0,300", "80,3,0,300,4080,4000000\n", "Discharging", "Mains", 0},
		{"0,3,0,300", "2,3,0,300,3612,100000\n", "Discharging", "Mains", 0},
		{"-5,2,0,9999,-1,-1\n", "2,2,0,600,3612,100000\n", "Charging", "Mains", 0},
		{"200,3,0,-999,8100,3000000 rest", "100,3,0,-200,8100,3000000\n", "Discharging", "Mains", 0},
		{"2147483647,2147483647,2147483647,-2147483648,2147483647,2147483647", "100,2,1,-200,4200,5000000\n", "Charging", "Mains", 1},
	};
	for (size_t i = 0; i < ARRAY_SIZE(T); i++) {
		EQ(put(T[i].in), strlen(T[i].in));
		STR(line(), T[i].out);
		STR(POWER_SUPPLY_STATUS_TEXT[get("battery", POWER_SUPPLY_PROP_STATUS)], T[i].status);
		STR(POWER_SUPPLY_TYPE_TEXT[find("charger")->desc->type], T[i].type);
		EQ(get("charger", POWER_SUPPLY_PROP_ONLINE), T[i].online);
		safe(T[i].in);
	}
	static const char *const BAD[] = {"", "\n", "50", "50,2,1", "a,b,c,d", "nonesuch", "50 2 1 300", ",,,"};
	EQ(put("41,3,0,299"), 10);
	for (size_t i = 0; i < ARRAY_SIZE(BAD); i++) {
		EQ(put(BAD[i]), -EINVAL);
		STR(line(), "41,3,0,299,3846,2050000\n");
	}
	EQ(put("none\n"), 5);
	STR(line(), "none\n");
	EQ(get("battery", POWER_SUPPLY_PROP_PRESENT), 0);
	EQ(get("charger", POWER_SUPPLY_PROP_ONLINE), 0);
	safe("none");
	EQ(put("41,3,0,299"), 10);
	EQ(get("battery", POWER_SUPPLY_PROP_PRESENT), 1);
}
static void sweep(void)
{
	char b[64];

	EQ(start("0,3,0,700"), 0);
	for (int l = -1; l <= 101; l++)
		for (int st = 0; st <= 6; st++)
			for (int plug = 0; plug <= 9; plug++) {
				snprintf(b, sizeof(b), "%d,%d,%d,%d", l, st, plug, l * 10);
				EQ(put(b), strlen(b));
				safe(b);
			}
}
static void events(void)
{
	struct power_supply *b, *c;
	char s[64];

	EQ(start("57,3,0,301"), 0);
	b = find("battery");
	c = find("charger");
	pass(60 * HZ);
	EQ(b->events, 0);
	put("56,3,0,301");	// the first one goes at once
	pass(2);
	EQ(b->events, 1);
	EQ(c->events, 0);
	put("56,3,0,301");	// the same again
	pass(60 * HZ);
	EQ(b->events, 1);
	put("56,2,1,301");	// plugged in
	pass(2);
	EQ(b->events, 2);
	EQ(c->events, 1);
	put("56,3,0,301");	// and out again: 10 seconds after the last one, not sooner
	pass(9 * HZ);
	EQ(b->events, 2);
	EQ(get("charger", POWER_SUPPLY_PROP_ONLINE), 0);	// who reads gets the new value at any time
	pass(2 * HZ);
	EQ(b->events, 3);
	EQ(c->events, 2);
	put("56,2,1,301");	// changed and changed back while waiting: nothing to tell
	put("56,3,0,301");
	pass(20 * HZ);
	EQ(b->events, 3);
	put("none");
	pass(2);
	EQ(b->events, 4);
	pass(20 * HZ);
	// a writer gone wild for 100 seconds, across the wrap of jiffies
	for (int i = 0; i < 100 * 50; i++) {
		snprintf(s, sizeof(s), "%d,3,%d,300", 2 + i % 90, i % 2);
		put(s);
		pass(HZ / 50);
	}
	EQ(b->events - 4 <= 12 && b->events - 4 >= 9, 1);
	pass(400 * HZ);
	EQ(batt_work.pending, 0);
}
static void failures(void)	// whatever cannot be made, nothing stays behind
{
	for (fail_at = 1; fail_at <= 5; fail_at++) {
		step = 0;
		batt_on = true;
		EQ(boot() < 0, 1);
		EQ(npsy, 0);
		EQ(nplat, 0);
		EQ(nfile, 0);
	}
	step = 0;
	EQ(boot(), 0);
	EQ(step, 5);
	EQ(npsy, 2);
}

int main(void)
{
	static const struct { const char *name; void (*fn)(void); } T[] = {
		{"no vmbatt=", none}, {"vmbatt=0", zero}, {"vmbatt=off", off}, {"vmbatt=1", full}, {"vmbatt=50%", garbage},
		{"too few numbers", garbage_warns}, {"what Android reads", words}, {"every level, status and plug", sweep},
		{"change events", events}, {"what cannot be made", failures},
	};
	int failed = 0, st;

	for (size_t i = 0; i < ARRAY_SIZE(T); i++) {
		fflush(stdout);
		pid_t p = fork();

		if (!p) {
			T[i].fn();
			printf("%s %s: %d checks\n", bad ? "FAIL" : "ok  ", T[i].name, checks);
			fflush(stdout);
			_exit(!!bad);
		}
		waitpid(p, &st, 0);
		failed += st != 0;
	}
	printf("%s\n", failed ? "FAIL" : "ok: the battery of patch 0125");
	return !!failed;
}
