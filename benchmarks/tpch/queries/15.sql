	select
		l_suppkey,
		sum(l_extendedprice * (1 - l_discount))
	from
		lineitem
	where
		l_shipdate >= date '1997-07-01'
		and l_shipdate < date '1997-10-01'
	group by
		l_suppkey;